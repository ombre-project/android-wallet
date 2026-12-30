#!/usr/bin/env python3.15
# /// script
# requires-python = ">=3.15"
# dependencies = []
# ///
# SPDX-License-Identifier: BSD-3-Clause
#
# Asks Ombre's own node, ombred, with the code of logic/ that the app uses: a node of each network, one for the public
# (--restricted-rpc), one that has to load the chain first, one with a login, and one without HTTPS. The others have
# HTTPS with a certificate that they make themselves, so nobody vouches for it. A small SOCKS5 proxy in this script
# plays Tor.
#
# One node runs at a time and takes about 300 MB of memory. All of them stay on this computer: they listen on 127.0.0.1,
# on free ports from 27000 to 27999, and connect to nobody. Their files are in a temporary folder in build/ that is
# deleted at the end. The check takes about half a minute.
#
# tests/run-tests.py runs it, because it needs the compiled classes:
#   python3.15 tests/node_check.py <Ombre's source folder> <Java> <class path of logic/ and its tests>
import sys

if sys.version_info < (3, 15):
    sys.exit(f"node_check.py needs Python 3.15 or newer; this is Python {sys.version.split()[0]}.")
import json, os, random, signal, socket, subprocess, tempfile, threading, time, urllib.request
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
START_LIMIT = 60   # seconds
ONION = "a" * 55 + "7.onion"

checks = 0

def same(got: object, expected: object, what: str) -> None:
    global checks
    if got != expected:
        raise RuntimeError(f"{what}\n  got      {got!r}\n  expected {expected!r}")
    checks += 1

def free_ports(count: int) -> list[int]:
    ports: list[int] = []
    for port in random.sample(range(27000, 28000), 1000):   # another test may be looking for some at the same time
        with socket.socket() as s:
            try:
                s.bind(("127.0.0.1", port))
                ports.append(port)
            except OSError:
                continue
        if len(ports) == count:
            return ports
    raise RuntimeError("no free ports from 27000 to 27999")

class Node:
    """One ombred process, which ends with the `with` block."""

    def __init__(self, program: Path, folder: Path, *options: str, login: str = "") -> None:
        self.port, p2p = free_ports(2)
        self.log = folder / "output.txt"
        folder.mkdir()
        self.command = [program, "--data-dir", folder, "--non-interactive", "--no-igd", "--no-zmq", "--log-level", "0",
                        "--check-updates", "disabled", "--disable-dns-checkpoints", "--p2p-bind-ip", "127.0.0.1",
                        "--p2p-bind-port", str(p2p), "--rpc-bind-port", str(self.port), *options]
        self.environment = {"HOME": str(folder), "PATH": os.environ["PATH"]} | ({"RPC_LOGIN": login} if login else {})

    def __enter__(self) -> "Node":
        with open(self.log, "wb") as output:
            self.process = subprocess.Popen(self.command, stdin=subprocess.DEVNULL, stdout=output,
                                            stderr=subprocess.STDOUT, env=self.environment)
        try:
            self.wait_for_start()
        except BaseException:   # a signal, too, must not leave the node behind
            self.__exit__()
            raise
        return self

    def wait_for_start(self) -> None:
        end = time.monotonic() + START_LIMIT
        while True:
            try:
                socket.create_connection(("127.0.0.1", self.port), 1).close()
                return
            except OSError as error:
                if self.process.poll() is not None or time.monotonic() > end:
                    raise RuntimeError(f"ombred did not start on port {self.port}: {error}\n"
                                       + self.log.read_text(errors="replace")[-2000:])
                time.sleep(0.1)

    def __exit__(self, *_) -> None:
        self.process.terminate()
        try:
            self.process.wait(15)
        except subprocess.TimeoutExpired:
            self.process.kill()
            self.process.wait()

class Proxy:
    """A SOCKS5 proxy (RFC 1928). It connects everybody to `port`, and writes down what name it was asked for."""

    def __init__(self, port: int) -> None:
        self.target, self.asked = port, []
        self.listener = socket.create_server(("127.0.0.1", 0))
        self.port = self.listener.getsockname()[1]
        threading.Thread(target=self.listen, daemon=True).start()

    def listen(self) -> None:
        while True:
            try:
                client, _ = self.listener.accept()
            except OSError:
                return
            threading.Thread(target=self.serve, args=(client,), daemon=True).start()

    def serve(self, client: socket.socket) -> None:
        with client, client.makefile("rwb", 0) as stream:
            stream.read(stream.read(2)[1])
            stream.write(b"\5\0")
            _, _, _, kind, size = stream.read(5)
            self.asked.append((kind, stream.read(size).decode(), int.from_bytes(stream.read(2), "big")))
            with socket.create_connection(("127.0.0.1", self.target)) as node:
                stream.write(b"\5\0\0\1" + bytes(6))
                threading.Thread(target=self.copy, args=(node, client), daemon=True).start()
                self.copy(client, node)

    @staticmethod
    def copy(source: socket.socket, target: socket.socket) -> None:
        try:
            while data := source.recv(2**16):
                target.sendall(data)
            target.shutdown(socket.SHUT_WR)
        except OSError:
            pass   # one of them has gone

def main() -> None:
    if len(sys.argv) != 4:
        sys.exit("usage: python3.15 tests/node_check.py <Ombre's source folder> <Java> <class path>")
    program, java, classpath = Path(sys.argv[1]) / "build/release/bin/ombred", sys.argv[2], sys.argv[3]

    def ask(what: str, questions: dict[str, str]) -> None:
        """Asks all questions with one Java program. The answers are the values of logic/ as Kotlin writes them."""
        command = [java, "-XX:+UseSerialGC", "-XX:TieredStopAtLevel=1", "-cp", classpath,
                   "cash.ombre.wallet.logic.AskNodeKt", *questions]
        output = subprocess.run(command, capture_output=True, text=True, timeout=200)
        answers = output.stdout.splitlines()
        same(output.returncode, 0, f"{what}: {output.stderr}")
        for question, answer, expected in zip(questions, answers, questions.values(), strict=True):
            same(answer, expected, f"{what}: {question}")
        print(f"{what}: {len(questions)} answers fit", flush=True)

    ready, other = "Ok(value=Ready)", "Ok(value=Refused(reason=OTHER_NETWORK))"
    closed = "Ok(value=Refused(reason=NETWORK_NOT_ALLOWED))"
    offline = "--offline"
    with tempfile.TemporaryDirectory(prefix="node-check-", dir=ROOT / "build") as name:
        folder = Path(name)
        with Node(program, folder / "testnet", offline, "--testnet") as node:
            proxy = Proxy(node.port)
            ask("testnet", {
                f"release testnet http://127.0.0.1:{node.port}": ready,
                f"debug testnet localhost:{node.port}": ready,
                f"release stagenet http://127.0.0.1:{node.port}": other,
                f"debug fakechain http://127.0.0.1:{node.port}": other,
                f"release mainnet http://127.0.0.1:{node.port}": closed,
                f"release testnet https://127.0.0.1:{node.port}": "Bad(reason=CERTIFICATE)",
                f"release testnet https://localhost:{node.port}": "Bad(reason=CERTIFICATE)",
                f"release testnet http://{ONION}:29744 127.0.0.1:{proxy.port}": ready,
                f"release testnet http://{ONION}:29744": "Bad(reason=NO_PROXY)",
                f"release testnet http://{ONION}:29744 127.0.0.1:{node.port}": "Bad(reason=PROXY)"})
            same(proxy.asked, [(3, ONION, 29744)], "what the proxy was asked for")
        with Node(program, folder / "stagenet", offline, "--stagenet") as node:
            ask("stagenet", {f"release stagenet http://127.0.0.1:{node.port}": ready,
                             f"release testnet http://127.0.0.1:{node.port}": other})
        with Node(program, folder / "regtest", offline, "--regtest", "--fixed-difficulty", "1") as node:
            ask("regtest", {f"debug fakechain http://127.0.0.1:{node.port}": ready,
                            f"release fakechain http://127.0.0.1:{node.port}": closed,
                            f"debug mainnet http://127.0.0.1:{node.port}": closed,
                            f"release testnet http://127.0.0.1:{node.port}": other})
        with Node(program, folder / "public", offline, "--testnet", "--restricted-rpc") as node:
            ask("for the public", {f"release testnet http://127.0.0.1:{node.port}": ready})
        with Node(program, folder / "loading", "--testnet", "--add-exclusive-node", "127.0.0.1:9") as node:
            ask("still loading", {
                f"release testnet http://127.0.0.1:{node.port}": "Ok(value=Syncing(height=1, targetHeight=1))"})
        with Node(program, folder / "login", offline, "--testnet", login="somebody:something") as node:
            ask("with a login", {f"release testnet http://127.0.0.1:{node.port}": "Bad(reason=LOGIN)"})
        with Node(program, folder / "plain", offline, "--testnet", "--rpc-ssl", "disabled") as node:
            ask("without HTTPS", {f"release testnet http://127.0.0.1:{node.port}": ready,
                                  f"release testnet https://127.0.0.1:{node.port}": "Bad(reason=NO_HTTPS)"})

if __name__ == "__main__":
    for number in (signal.SIGTERM, signal.SIGHUP):   # so that the node is stopped and the folder deleted
        signal.signal(number, lambda received, _: sys.exit(128 + received))
    try:
        main()
    except RuntimeError as error:
        sys.exit(f"FAIL {error}")
    print(f"PASS {checks} checks")
