#!/usr/bin/env python3.15
# /// script
# requires-python = ">=3.15"
# dependencies = []
# ///
# SPDX-License-Identifier: BSD-3-Clause
#
# Uses wallets the way the app will: with the code of bridge/ and Ombre's real wallet library, on a private chain
# (regtest) that this script makes in a few seconds. Ombre's own program ombre-wallet-rpc has the same wallets at the
# same time, and both have to agree:
#   - making, restoring and opening wallets; wrong passwords, damaged files, files that others wrote;
#   - receiving, the history, accounts, addresses, notes and labels in any script;
#   - paying, with everything that can go wrong: too little, locked, spent twice, no answer from the node;
#   - proofs and signatures, made by one and checked by the other;
#   - a refresh that others interrupt, a node that hangs, goes away, or has no valid certificate;
#   - what is left behind: no output, no log, no file outside the wallets' folder, no thread, no secret in the memory.
#
# Four programs run at the same time, with about 650 MB of memory together, most of it for the node. They stay on this
# computer: they use the ports from 27000 to 27999 on 127.0.0.1, and connect to nobody else. All files are in a
# temporary folder in build/ that is deleted at the end. The check takes one or two minutes.
#
# tests/run-tests.py runs it, because it needs the compiled classes and build/bridge/libombre.so:
#   python3.15 tests/bridge_check.py <Ombre's source folder> <Java> <class path of bridge/ and its tests>
import sys

if sys.version_info < (3, 15):
    sys.exit(f"bridge_check.py needs Python 3.15 or newer; this is Python {sys.version.split()[0]}.")
import itertools, json, os, queue, re, secrets, shutil, signal, socket, subprocess, tempfile, threading, time
import urllib.request
from collections.abc import Callable
from pathlib import Path

sys.dont_write_bytecode = True
import node_check, reference, wallet_check

ROOT = Path(__file__).resolve().parent.parent
LIBRARY = ROOT / "build/bridge/libombre.so"
LIMIT = 120         # seconds for one answer
COIN = reference.COIN
REGTEST = "fakechain"
PASSWORD = "secret\0 \u00fc \U0001f418"   # those of the app are random bytes, zeros among them
TEXT = "B\u00fcro \U0001f418 \u0633\u0644\u0627\u0645 = ; & \\ \" ' %41 \t\n"   # nothing in it may change on its way
NOWHERE = "ab" * 32

checks = 0

def check(ok: bool, what: str) -> None:
    global checks
    if not ok:
        raise RuntimeError(what)
    checks += 1

def same(got: object, expected: object, what: str) -> None:
    check(got == expected, f"{what}\n  got      {got!r}\n  expected {expected!r}")

class App:
    """A Java program that uses wallets like the app does: UseWallets.kt. It ends with the `with` block."""

    def __init__(self, java: str, classpath: str, folder: Path,
                 memory: tuple[str, ...] = ("-Xmx256m", "-XX:+UseSerialGC")) -> None:
        self.folder, self.home, self.rings = folder, folder / "home", folder / "rings"
        # -Xcheck:jni makes Java complain about every mistake in the use of JNI.
        self.command = [java, "-Xcheck:jni", *memory, "-XX:TieredStopAtLevel=1", "-XX:-UsePerfData",
                        "--enable-native-access=ALL-UNNAMED", f"-Djava.io.tmpdir={folder / 'tmp'}",
                        "-Dstdin.encoding=UTF-8", "-Dstdout.encoding=UTF-8", "-Dstderr.encoding=UTF-8",
                        "-cp", classpath, "cash.ombre.wallet.bridge.UseWalletsKt", LIBRARY, self.rings]
        self.numbers, self.waiting, self.noise = itertools.count(1), {}, []

    def __enter__(self) -> "App":
        for part in (self.home, self.rings, self.folder / "tmp"):
            part.mkdir(parents=True, exist_ok=True)
        self.process = subprocess.Popen(
            [str(part) for part in self.command], cwd=self.folder, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT, env={"HOME": str(self.home), "PATH": os.environ["PATH"], "LC_ALL": "C.UTF-8"})
        ready = self.waiting["ready"] = queue.SimpleQueue()
        threading.Thread(target=self.listen, daemon=True).start()
        try:
            self.take(ready, "the start")
        except BaseException:   # a signal, too, must not leave the program behind
            self.__exit__()
            raise
        return self

    def listen(self) -> None:
        for raw in self.process.stdout:
            line = raw.decode(errors="replace").rstrip("\n")
            try:
                number, answer = ("ready", None) if line == '"ready"' else json.loads(line)
                self.waiting.pop(number).put(answer)
            except (ValueError, KeyError, TypeError):
                self.noise.append(line)
        for answer in list(self.waiting.values()):
            answer.put({"exception": "the program has ended"})

    def take(self, answers: queue.SimpleQueue, what: str) -> object:
        try:
            answer = answers.get(timeout=LIMIT)
        except queue.Empty:
            answer = {"exception": f"no answer after {LIMIT} seconds"}
        if isinstance(answer, dict) and "exception" in answer:
            raise RuntimeError(f"{what}: {answer['exception']}\n" + "\n".join(self.noise[-50:]))
        return answer

    def begin(self, what: str, file: Path, *rest: object) -> Callable[[], object]:
        """Asks for something. The result waits for the answer: a value, or {"problem": ...}."""
        number, answers = next(self.numbers), queue.SimpleQueue()
        self.waiting[number] = answers
        self.process.stdin.write(json.dumps([number, what, str(file), *rest]).encode() + b"\n")
        self.process.stdin.flush()
        return lambda: self.take(answers, what)

    def ask(self, what: str, file: Path, *rest: object) -> object:
        return self.begin(what, file, *rest)()

    def do(self, what: str, file: Path, *rest: object) -> object:
        """Like ask(), for what has to work."""
        answer = self.ask(what, file, *rest)
        check(not (isinstance(answer, dict) and "problem" in answer), f"{what}: {answer}")
        return answer

    def refuses(self, problem: str, what: str, file: Path, *rest: object) -> None:
        """`problem` is how the problem begins, as Kotlin writes it."""
        answer = self.ask(what, file, *rest)
        text = answer.get("problem", "") if isinstance(answer, dict) else ""
        check(text.startswith(problem), f"{what}\n  got      {answer!r}\n  expected {problem!r}")

    def counts(self) -> tuple[int, int]:
        """How many threads and open files it has."""
        folder = Path(f"/proc/{self.process.pid}")
        return len(os.listdir(folder / "task")), len(os.listdir(folder / "fd"))

    def __exit__(self, *_) -> None:
        self.process.stdin.close()
        try:
            self.process.wait(15)
        except subprocess.TimeoutExpired:
            self.process.kill()
            self.process.wait()

class Way:
    """The way to a node, through this script, which can block it."""

    def __init__(self, target: int) -> None:
        self.target, self.connections, self.is_open, self.pause = target, [], threading.Event(), 0.0
        self.is_open.set()
        self.swallow = b""   # an answer to a request with this in it gets lost
        self.requests: list[bytes] = []
        self.answers = 0
        self.listener = socket.create_server(("127.0.0.1", 0))
        self.address = f"http://127.0.0.1:{self.listener.getsockname()[1]}"
        threading.Thread(target=self.listen, daemon=True).start()

    def listen(self) -> None:
        while True:
            client, _ = self.listener.accept()
            try:
                node = socket.create_connection(("127.0.0.1", self.target))
            except OSError:
                client.close()
                continue
            self.connections += [client, node]
            for source, target in ((client, node), (node, client)):
                threading.Thread(target=self.copy, args=(source, target, source is node), daemon=True).start()

    def copy(self, source: socket.socket, target: socket.socket, is_answer: bool) -> None:
        try:
            while data := source.recv(2**16):
                self.is_open.wait()
                if is_answer:
                    time.sleep(self.pause)
                    if self.swallow == b"now":
                        break
                else:
                    self.requests.append(data)
                    if self.swallow and self.swallow in data:
                        self.swallow = b"now"
                self.answers += is_answer   # before the library can go on
                target.sendall(data)
        except OSError:
            pass   # one of them has gone
        for end in (source, target):
            try:
                end.shutdown(socket.SHUT_RDWR)
            except OSError:
                pass

    def quiet(self) -> None:
        """The library has a thread that asks the node by itself, and every payment wakes it. After the bridge's answer,
        it has to rest again: a wallet is not made for two threads."""
        requests, answers = len(self.requests), self.answers
        time.sleep(1)
        same((self.requests[requests:], self.answers - answers), ([], 0), "traffic that nobody has asked for")

    def cut(self) -> None:
        for end in self.connections:
            try:
                end.shutdown(socket.SHUT_RDWR)
            except OSError:
                pass
        self.connections.clear()

class Chain:
    """The private chain. Its first coins go to the bank, a wallet of ombre-wallet-rpc."""

    def __init__(self, node: node_check.Node, bank: wallet_check.Wallet) -> None:
        self.node, self.bank = node, bank
        self.good("create_wallet", filename="bank", password="", language="English")
        self.address = self.good("get_address")["address"]

    def good(self, method: str, wallet: wallet_check.Wallet | None = None, **params) -> dict:
        result = (wallet or self.bank).call(method, **params)
        check("error" not in result, f"ombre-wallet-rpc, {method}: {result}")
        return result

    def ask(self, path: str, **params) -> dict:
        request = urllib.request.Request(f"http://127.0.0.1:{self.node.port}/{path}", json.dumps(params).encode(),
                                         {"Content-Type": "application/json"})
        opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
        with opener.open(request, timeout=LIMIT) as answer:
            return json.load(answer)

    def mine(self, blocks: int, address: str = "") -> None:
        # ombred puts a payment into a block only after it has passed it on, a moment after it got it.
        end = time.monotonic() + LIMIT
        while not all(one["relayed"] for one in self.ask("get_transaction_pool").get("transactions", [])):
            if time.monotonic() > end:
                raise RuntimeError(f"ombred has not passed on every payment after {LIMIT} seconds")
            time.sleep(0.05)
        reply = self.ask("json_rpc", jsonrpc="2.0", id="0", method="generateblocks",
                         params={"amount_of_blocks": blocks, "wallet_address": address or self.address})
        check("result" in reply, f"generateblocks: {reply}")
        self.good("refresh")

    def fee(self, transaction: str) -> int:
        reply = self.ask("get_transactions", txs_hashes=[transaction], decode_as_json=True)
        return json.loads(reply["txs"][0]["as_json"])["rct_signatures"]["txnFee"]

    def pay(self, *targets: tuple[str, int]) -> str:
        """The bank pays. The result is the ID of the transaction."""
        return self.good("transfer", destinations=[{"address": a, "amount": n} for a, n in targets])["tx_hash"]

def expected_address(words: list[str], network: str = "mainnet") -> tuple[str, str, str]:
    """Address, view key and spend key, as tests/reference.py calculates them from the words."""
    spend, problem = reference.read_seed(" ".join(words))
    same(problem, None, "the words")
    view = reference.hash_to_scalar(reference.scalar(spend))
    return (reference.subaddress(network, spend, view, 0, 0), reference.scalar(view).hex(), reference.scalar(spend).hex())

# ------------------------------------------------------------------ the files
def check_files(app: App, chain: Chain, folder: Path) -> tuple[Path, list[str]]:
    alice = folder / "alice"
    shorter = "bridge: the request is shorter than expected"
    same(app.do("broken requests", alice),
         ["bridge: there is no such function"] * 2 + ["bridge: a wallet is missing, or one too many",
          "bridge: the request is longer than expected", shorter, shorter, "bridge: there is no such network",
          "bridge: this number is too large"], "answers to broken requests")
    address, is_watch_only, height = app.do("create", alice, REGTEST, PASSWORD, 0)
    words = app.do("words", alice)
    expected, view, spend = expected_address(words)
    same((address, is_watch_only, height), (expected, False, 1), "a new wallet")
    same(app.do("keys", alice), [view, spend], "its keys")
    same(sorted((file.name, oct(file.stat().st_mode & 0o777)) for file in folder.iterdir() if file.is_file()),
         [("alice", "0o600"), ("alice.keys", "0o600")], "its files")
    app.refuses("InUse", "open", alice, REGTEST, PASSWORD)
    for network, name in (("testnet", "testnet"), ("stagenet", "stagenet")):
        other = folder / name
        address = app.do("create", other, network, PASSWORD, 0)[0]
        same(address, expected_address(app.do("words", other), name)[0], f"address on {name}")
        app.do("close", other)
        same(app.do("open", other, network, PASSWORD)[0], address, f"opened on {name}")
        app.do("close", other)
        app.refuses("Other", "open", other, REGTEST, PASSWORD)
        app.refuses("Missing", "open", folder / f"{name}2", network, PASSWORD)
        app.refuses("Exists", "create", other, network, PASSWORD, 0)

    # The same wallet, restored in every way, here and by ombre-wallet-rpc
    from_words, from_keys, watching = (folder / name for name in ("from words", "from keys", "watching"))
    same(app.do("restore", from_words, REGTEST, PASSWORD, " ".join(words).upper(), 7), [expected, False, 1], "from words")
    same(app.do("restore from keys", from_keys, REGTEST, PASSWORD, expected, view, spend, 7), [expected, False, 1],
         "from keys")
    same(app.do("restore from keys", watching, REGTEST, PASSWORD, expected, view, None, 7), [expected, True, 1],
         "watching")
    for file in (from_words, from_keys):
        same((app.do("words", file), app.do("keys", file)), (words, [view, spend]), f"words and keys, {file.name}")
    same((app.do("words", watching), app.do("keys", watching)), (None, [view, None]), "words and keys, watching")
    other_view = reference.scalar(5).hex()
    app.refuses("Mismatch", "restore from keys", folder / "x", REGTEST, PASSWORD, expected, other_view, spend, 7)
    app.refuses("Mismatch", "restore from keys", folder / "x", REGTEST, PASSWORD, expected, view, other_view, 7)
    check(not (folder / "x").exists(), "nothing is written for keys that do not belong together")
    # With a view key that has nothing to do with the spend key, there are no words: they would mean another address.
    own = reference.subaddress("mainnet", int.from_bytes(bytes.fromhex(spend), "little"), 5, 0, 0)
    same(app.do("restore from keys", folder / "x", REGTEST, PASSWORD, own, other_view, spend, 7), [own, False, 1], "x")
    same((app.do("words", folder / "x"), app.do("keys", folder / "x")), (None, [other_view, spend]), "words and keys, x")
    app.do("close", folder / "x")
    seed = " ".join(words)
    same(chain.bank.call("restore_deterministic_wallet", filename="", seed=seed, password="")["address"], expected,
         "what ombre-wallet-rpc restores from the words")
    chain.good("open_wallet", filename="bank", password="")

    # Closed and opened again; the height is that of the file with the keys, even if the other one is lost
    for file in (from_words, from_keys, watching):
        app.do("close", file)
        for password in ("", PASSWORD + " ", PASSWORD.partition("\0")[0]):
            app.refuses("WrongPassword", "open", file, REGTEST, password)
    from_words.unlink()
    for file in (from_words, from_keys, watching):
        same(app.do("open", file, REGTEST, PASSWORD), [expected, file == watching, 1], f"{file.name}, opened")
        same(app.do("restore height", file), 7, f"{file.name}: height")
        app.do("close", file)
    app.refuses("NetworkNotAllowed", "open", from_words, "mainnet", PASSWORD)

    # Damaged files
    good, keys = from_words.read_bytes(), Path(f"{from_words}.keys").read_bytes()
    for content in (b"", good[:len(good) // 2], secrets.token_bytes(3000)):
        from_words.write_bytes(content)
        app.refuses("Other", "open", from_words, REGTEST, PASSWORD)
        app.refuses("WrongPassword", "rebuild", from_words, REGTEST, "")
        same(from_words.read_bytes(), content, "a damaged file after a wrong password")
        same(app.do("rebuild", from_words, REGTEST, PASSWORD), [expected, False, 1], "without the damaged file")
        same(Path(f"{from_words}.damaged").read_bytes(), content, "the damaged file")
        app.do("close", from_words)
        app.do("open", from_words, REGTEST, PASSWORD)
        app.do("close", from_words)
    for content in (b"", keys[:len(keys) // 2], secrets.token_bytes(500)):
        Path(f"{from_words}.keys").write_bytes(content)
        app.refuses("Other", "open", from_words, REGTEST, PASSWORD)
    good = watching.read_bytes()
    watching.write_bytes(b"damaged")
    app.refuses("Other", "open", watching, REGTEST, PASSWORD)   # the password is not the problem
    watching.write_bytes(good)
    print("files: made, restored, opened, damaged and rebuilt", flush=True)
    return alice, words

# ------------------------------------------------------------------ receiving
def history(app: App, file: Path) -> list[tuple]:
    """What the app and ombre-wallet-rpc both say about a payment, in the same words. Where a payment went, and with
    what ID, only the wallet knows that has sent it. As long as no block has it, its time is when the wallet saw it."""
    return sorted((one["id"], one["isIncoming"], one["state"] == "WAITING", one["amount"], one["fee"], one["height"],
                   one["time"] if one["height"] else 0, one["account"], tuple(one["addresses"]),
                   one["isIncoming"] and one["paymentId"] or "",
                   one["note"], one["unlockTime"] if one["isIncoming"] else 0, one["isMined"], one["confirmations"])
                  for one in app.do("history", file))

def twin_history(chain: Chain, twin: wallet_check.Wallet) -> list[tuple]:
    chain.good("refresh", twin)
    kinds = dict.fromkeys(("in", "out", "pending", "pool", "failed"), True)
    lines = []
    for kind, found in chain.good("get_transfers", twin, all_accounts=True, **kinds).items():
        is_incoming, is_waiting = kind in ("in", "pool"), kind in ("pending", "pool")
        for one in found:
            own = one["subaddr_index"]["major"], tuple(sorted(index["minor"] for index in one["subaddr_indices"]))
            lines.append((one["txid"], is_incoming, is_waiting, one["amount"], 0 if kind == "pool" else one["fee"],
                          one["height"], one["timestamp"] if one["height"] else 0, *own,
                          one["payment_id"].removeprefix("0" * 16) if is_incoming else "", one["note"],
                          one["unlock_time"] if is_incoming else 0, one["type"] == "block", one.get("confirmations", 0)))
    return sorted(lines)

def check_receiving(app: App, chain: Chain, twin: wallet_check.Wallet, alice: Path, words: list[str]) -> None:
    address = app.do("addresses", alice, 0)[0][2]
    chain.good("restore_deterministic_wallet", twin, filename="twin", seed=" ".join(words), password="")
    chain.mine(1, address)
    chain.mine(100)
    app.do("connect", alice, f"http://127.0.0.1:{chain.node.port}", None, True)
    same(app.do("refresh", alice), {"height": 102, "nodeHeight": 102, "hasNews": True}, "the first refresh")
    same(app.do("height", alice), 102, "height")
    same(app.do("refresh", alice), {"height": 102, "nodeHeight": 102, "hasNews": False}, "nothing new")
    (mined,) = app.do("history", alice)
    same((mined["isMined"], mined["unlockTime"], mined["confirmations"]), (True, 61, 101), "a mined coin")
    same(app.do("accounts", alice), [{"number": 0, "label": "Primary account", "balance": mined["amount"],
                                      "available": mined["amount"]}], "accounts")

    # Accounts and addresses; tests/reference.py calculates them, too
    spend, _ = reference.read_seed(" ".join(words))
    view = reference.hash_to_scalar(reference.scalar(spend))
    same(app.do("add account", alice, TEXT), 1, "the number of the new account")
    same(app.do("add address", alice, 0, "\0")[:2], [1, "\0"], "a new address")
    app.do("add address", alice, 1, "")
    app.do("set label", alice, 1, 1, TEXT * 500)
    own = {}
    for account, labels in ((0, ["Primary account", "\0"]), (1, [TEXT, TEXT * 500])):
        addresses = [reference.subaddress("mainnet", spend, view, account, index) for index in range(2)]
        same(app.do("addresses", alice, account), [[i, labels[i], addresses[i]] for i in range(2)], f"account {account}")
        own |= {(account, index): addresses[index] for index in range(2)}
    same([one["label"] for one in app.do("accounts", alice)], ["Primary account", TEXT], "labels of the accounts")
    app.refuses("Other", "add address", alice, 2, "")
    app.refuses("Other", "set label", alice, 0, 2, "")
    app.refuses("Other", "set label", alice, 2, 0, "")

    integrated = chain.good("make_integrated_address", twin, payment_id="1234567890abcdef")["integrated_address"]
    chain.pay((own[0, 0], 5 * COIN), (own[0, 1], 1), (own[1, 1], 2 * COIN))
    chain.pay((own[1, 0], 123))
    chain.pay((integrated, 3 * COIN))
    before = app.do("accounts", alice)
    app.do("refresh", alice)
    waiting = [one for one in app.do("history", alice) if one["state"] == "WAITING"]
    same(len(waiting), 5, "payments that wait for a block")
    check(all(abs(one["time"] - time.time()) < LIMIT for one in waiting), "when they were seen")
    same(history(app, alice), twin_history(chain, twin), "the history with payments that wait")
    same(app.do("accounts", alice)[0]["available"], before[0]["available"], "what can be spent now")
    chain.mine(1)
    same(app.do("refresh", alice)["hasNews"], True, "news")
    same(history(app, alice), twin_history(chain, twin), "the history")
    same([one["paymentId"] for one in app.do("history", alice) if one["amount"] == 3 * COIN], ["1234567890abcdef"], "ID")
    # New coins are locked for 10 blocks.
    first, second = app.do("accounts", alice)
    same((first["balance"] - first["available"], second["balance"], second["available"]),
         (8 * COIN + 1, 2 * COIN + 123, 0), "locked coins")
    chain.mine(8)
    app.do("refresh", alice)
    same(app.do("accounts", alice)[1]["available"], 0, "9 blocks later")
    chain.mine(1)
    app.do("refresh", alice)
    same(app.do("accounts", alice)[1]["available"], 2 * COIN + 123, "10 blocks later")
    chain.good("refresh", twin)
    balance = chain.good("get_accounts", twin)["subaddress_accounts"]
    same([(one["balance"], one["available"]) for one in app.do("accounts", alice)],
         [(one["balance"], one["unlocked_balance"]) for one in balance], "balances")

    # Notes: the chain does not know them, so they have to be in the file at once.
    note = TEXT * 1000 + "\0"
    app.do("set note", alice, waiting[0]["id"], note)
    same(app.do("is saved", alice), True, "saved")
    copy = alice.with_name("copy")
    for end in ("", ".keys"):
        shutil.copy(f"{alice}{end}", f"{copy}{end}")
    app.do("open", copy, REGTEST, PASSWORD)
    same({one["note"] for one in app.do("history", copy) if one["id"] == waiting[0]["id"]}, {note}, "the note in the file")
    same(app.do("addresses", copy, 1), app.do("addresses", alice, 1), "the labels in the file")

    # If the file cannot be written, the app gets to know that. The wallet can be closed all the same.
    in_the_way = Path(f"{copy}.new")   # the library writes there first
    in_the_way.mkdir()
    app.do("set note", copy, waiting[0]["id"], "lost")
    same(app.do("is saved", copy), False, "not saved")
    app.refuses("Other", "save", copy)
    app.refuses("Other", "close", copy)
    app.refuses("Closed", "accounts", copy)
    in_the_way.rmdir()
    app.do("open", copy, REGTEST, PASSWORD)
    same({one["note"] for one in app.do("history", copy) if one["id"] == waiting[0]["id"]}, {note}, "the last note saved")
    app.do("set note", copy, waiting[0]["id"], "")
    same(app.do("is saved", copy), True, "saved again")
    app.do("close", copy)
    app.do("set note", alice, waiting[0]["id"], "")
    app.refuses("Other", "set note", alice, "xyz", "")
    print("receiving: both wallets agree", flush=True)

# ------------------------------------------------------------------ paying
def check_paying(app: App, chain: Chain, twin: wallet_check.Wallet, alice: Path) -> str:
    def bank_got(transaction: str) -> list[int]:
        chain.good("refresh")
        found = chain.good("get_transfers", **{"in": True, "pool": True}, all_accounts=True)
        return sorted(one["amount"] for all in found.values() for one in all if one["txid"] == transaction)

    second = chain.good("create_address", account_index=0)["address"]
    integrated = chain.good("make_integrated_address", payment_id="00000000000000ff")["integrated_address"]
    before = app.do("accounts", alice)[0]
    estimate = app.do("estimate fee", alice, 1, "LOW")
    check(estimate < app.do("estimate fee", alice, 1, "HIGH"), "a high priority costs more")
    app.refuses("IntegratedNotAlone", "prepare", alice, [[chain.address, COIN], [integrated, 9]], 0, "LOW")
    payment = app.do("prepare", alice, [[chain.address, COIN], [second, 7], [chain.address, 9]], 0, "LOW")
    same(payment["amount"], COIN + 16, "amount")
    check(estimate <= payment["fee"] < 10 * estimate, f"fee: {payment['fee']}, estimate: {estimate}")
    same(app.do("accounts", alice)[0], before, "nothing has happened yet")
    (transaction,) = payment["ids"]
    same(bank_got(transaction), [], "nothing has been sent yet")
    app.do("send", alice, transaction)
    same(bank_got(transaction), [7, COIN + 9], "what the bank gets")   # it adds up what one address gets
    same(chain.fee(transaction), payment["fee"], "the fee in the chain")
    app.refuses("Other", "send", alice, transaction)
    def in_history(transaction: str) -> list:
        (sent,) = [one for one in app.do("history", alice) if one["id"] == transaction]
        return [sent[name] for name in ("isIncoming", "state", "amount", "fee", "paymentId")] + sorted(sent["destinations"])

    same(in_history(transaction), [False, "WAITING", COIN + 16, payment["fee"], None, [chain.address, 9],
                                   [chain.address, COIN], [second, 7]], "in the history")
    same(app.do("accounts", alice)[0]["balance"], before["balance"] - payment["fee"] - COIN - 16, "balance")
    payment = app.do("prepare", alice, [[integrated, 5]], 0, "HIGH")
    app.do("send", alice, payment["ids"][0])
    same(in_history(payment["ids"][0]), [False, "WAITING", 5, payment["fee"], "00000000000000ff", [integrated, 5]],
         "a payment with an ID")
    same(bank_got(payment["ids"][0]), [5], "a payment with an ID, at the bank")

    # Refused before anything is sent
    everything = app.do("accounts", alice)[0]["balance"]
    app.refuses("NotEnough", "prepare", alice, [[chain.address, everything]], 0, "AUTOMATIC")
    app.refuses("NotEnough", "prepare", alice, [[chain.address, reference.SUPPLY]] * 2, 0, "AUTOMATIC")
    app.refuses("Other", "prepare", alice, [[chain.address, 0]], 0, "AUTOMATIC")
    app.refuses("Other", "prepare all", alice, chain.address, 7, "AUTOMATIC")

    # Everything in account 1, and a payment that makes way for another one
    first = app.do("prepare", alice, [[chain.address, 5]], 1, "MEDIUM")["ids"][0]
    payment = app.do("prepare all", alice, second, 1, "LOW")
    app.refuses("Other", "send", alice, first)
    app.do("send", alice, payment["ids"][0])
    same(bank_got(payment["ids"][0]), [payment["amount"]], "everything")
    account = app.do("accounts", alice)[1]
    check(payment["amount"] + payment["fee"] + account["balance"] == 2 * COIN + 123 and account["balance"] <= 123,
          f"what is left in account 1: {account}, {payment}")
    chain.mine(10)
    app.do("refresh", alice)
    dropped = app.do("prepare", alice, [[chain.address, 5]], 0, "LOW")["ids"][0]
    app.do("drop", alice, dropped)
    app.refuses("Other", "send", alice, dropped)
    app.refuses("Other", "drop", alice, dropped)
    same(len([one for one in app.do("history", alice) if one["state"] != "CONFIRMED"]), 0, "all payments are confirmed")
    same(history(app, alice), twin_history(chain, twin), "the history after paying")

    # The same coins twice
    copy = alice.with_name("copy")
    app.do("open", copy, REGTEST, PASSWORD)
    app.do("connect", copy, f"http://127.0.0.1:{chain.node.port}", None, False)
    app.do("refresh", copy)
    here = app.do("prepare all", alice, chain.address, 0, "LOW")["ids"][0]
    there = app.do("prepare all", copy, chain.address, 0, "HIGH")["ids"][0]
    app.do("send", alice, here)
    app.refuses(f"NotSent(sent=[], left=[{there}], text=transaction <{there}> was rejected", "send", copy, there)
    app.do("refresh", copy)
    same([one["id"] for one in app.do("history", copy) if one["state"] == "WAITING"], [here], "what counts")
    app.do("close", copy)
    chain.mine(1)
    print("paying: the bank gets what the app sends", flush=True)
    return transaction

# ------------------------------------------------------------------ proofs
def check_proofs(app: App, chain: Chain, twin: wallet_check.Wallet, alice: Path, sent: str) -> None:
    """Each proof is made by one side and checked by the other, with a message that contains everything."""
    app.do("refresh", alice)
    chain.good("refresh", twin)
    own = app.do("addresses", alice, 0)[0][2]
    key = app.do("transaction key", alice, sent)
    reply = chain.good("check_tx_key", txid=sent, tx_key=key, address=chain.address)
    same(app.do("check transaction key", alice, sent, key, chain.address), [COIN + 9, False, reply["confirmations"]],
         "what the key shows")
    same(reply["received"], COIN + 9, "what the key shows to ombre-wallet-rpc")
    app.refuses("Other", "transaction key", alice, NOWHERE)
    app.refuses("Other", "check transaction key", alice, sent, "12", chain.address)

    proof = app.do("transaction proof", alice, sent, chain.address, TEXT)
    reply = chain.good("check_tx_proof", txid=sent, address=chain.address, message=TEXT, signature=proof)
    same((reply["good"], reply["received"]), (True, COIN + 9), "a transaction proof")
    received = [COIN + 9, False, reply["confirmations"]]
    same(app.do("check transaction proof", alice, sent, chain.address, TEXT, proof), received, "its own proof")
    same(app.do("check transaction proof", alice, sent, chain.address, "", proof), None, "another message")
    proof = chain.good("get_tx_proof", txid=sent, address=chain.address, message=TEXT)["signature"]
    same(app.do("check transaction proof", alice, sent, chain.address, TEXT, proof), received, "the bank's proof")
    app.refuses("Other", "check transaction proof", alice, sent, chain.address, TEXT, "x")
    app.refuses("Other(text=InProofs are not allowed", "transaction proof", alice, sent, own, "")

    proof = app.do("spend proof", alice, sent, TEXT)
    same(chain.good("check_spend_proof", txid=sent, message=TEXT, signature=proof)["good"], True, "a spend proof")
    same([app.do("check spend proof", alice, sent, text, proof) for text in (TEXT, "")], [True, False], "its own")
    theirs = chain.pay((own, 6 * COIN))
    chain.mine(10)
    app.do("refresh", alice)
    proof = chain.good("get_spend_proof", txid=theirs, message=TEXT)["signature"]
    same(app.do("check spend proof", alice, theirs, TEXT, proof), True, "the bank's spend proof")
    app.refuses("Other", "spend proof", alice, theirs, "")

    balance = sum(one["balance"] for one in app.do("accounts", alice))
    proof = app.do("reserve proof", alice, TEXT)
    reply = chain.good("check_reserve_proof", address=own, message=TEXT, signature=proof)
    same((reply["good"], reply["total"], reply["spent"]), (True, balance, 0), "a reserve proof")
    same([app.do("check reserve proof", alice, own, text, proof) for text in (TEXT, "")], [[balance, 0], None], "its own")
    proof = app.do("reserve proof", alice, 0, COIN, "")
    check(chain.good("check_reserve_proof", address=own, message="", signature=proof)["total"] >= COIN, "at least 1 OMB")
    app.refuses("Other", "reserve proof", alice, 0, reference.SUPPLY, "")
    app.refuses("Other(text=Reserve proof message must not contain NUL", "reserve proof", alice, "a\0b")
    proof = chain.good("get_reserve_proof", all=False, account_index=0, amount=COIN, message=TEXT)["signature"]
    check(app.do("check reserve proof", alice, chain.address, TEXT, proof)[0] >= COIN, "the bank's reserve proof")

    for text in (TEXT, "", "a\0b", TEXT * 2000):
        for place in ((0, 0), (1, 1)):
            address = app.do("addresses", alice, place[0])[place[1]][2]
            signature = app.do("sign", alice, text, address)
            if "\0" not in text:   # ombre-wallet-rpc does not get to see what comes after it
                reply = chain.good("verify", data=text, address=address, signature=signature)
                same((reply["good"], reply["signature_type"]), (True, "spend"), f"a signature by address {place}")
            same(app.do("is signature", alice, text, address, signature), True, f"its own, by address {place}")
            same(app.do("is signature", alice, text + "x", address, signature), False, "of another message")
            same(app.do("is signature", alice, text, chain.address, signature), False, "by another address")
    signature = chain.good("sign", data=TEXT)["signature"]
    same(app.do("is signature", alice, TEXT, chain.address, signature), True, "the bank's signature")
    app.refuses("Other", "sign", alice, "", chain.address)
    print("proofs and signatures: each side accepts those of the other", flush=True)

# ------------------------------------------------------------------ watching
def check_watching(app: App, chain: Chain, alice: Path) -> None:
    watching = alice.with_name("watching")
    app.do("open", watching, REGTEST, PASSWORD)
    app.refuses("Other", "refresh", watching)   # nobody has told it of a node yet
    app.do("connect", watching, f"http://127.0.0.1:{chain.node.port}", None, False)
    app.do("refresh", watching)
    everything = [one for one in app.do("history", alice) if one["height"] >= 7]   # it does not look before that
    incoming, paid = ([one for one in everything if one["isIncoming"] == way] for way in (True, False))
    seen = app.do("history", watching)
    # It cannot see that coins are spent. The change of such a payment looks like one that comes in.
    change = [one for one in seen if one["id"] in {one["id"] for one in paid}]
    check(change and all(one["isIncoming"] for one in change), "change")
    order = lambda one: (one["id"], one["amount"])
    same(sorted((one for one in seen if one not in change), key=order), sorted(incoming, key=order), "what comes in")
    address, transaction = app.do("addresses", watching, 0)[0][2], incoming[0]["id"]
    for what, *rest in (("prepare", [[chain.address, 5]], 0, "LOW"), ("prepare all", chain.address, 0, "LOW"),
                        ("sign", "", address), ("spend proof", transaction, ""), ("reserve proof", "")):
        app.refuses("WatchOnly", what, watching, *rest)
    proof = app.do("transaction proof", watching, transaction, address, TEXT)   # for that, the view key is enough
    reply = chain.good("check_tx_proof", txid=transaction, address=address, message=TEXT, signature=proof)
    same(reply["good"], True, "a proof of what came in")
    app.do("close", watching)
    print("watching: it sees what comes in and can do no harm", flush=True)

# ------------------------------------------------------------------ the node
def check_node(app: App, chain: Chain, alice: Path) -> None:
    way, port = Way(chain.node.port), chain.node.port
    height = app.do("refresh", alice)["height"]
    accounts, everything = app.do("accounts", alice), history(app, alice)
    app.do("connect", alice, way.address, None, False)
    app.do("refresh", alice)

    # Reading the chain again from a later block on: what was before is gone, until it is read from the start again.
    later = height - 5
    same(app.do("rescan", alice, later)["height"], height, "a rescan from a later block on")
    check(accounts != app.do("accounts", alice) and all(one["height"] >= later for one in app.do("history", alice)),
          "what the wallet has found since then")

    # A refresh that takes long makes way for others, and goes on after them.
    way.pause = 0.3
    rescan = app.begin("rescan", alice, 0)
    time.sleep(0.8)
    begin = time.monotonic()
    app.do("words", alice)
    check(time.monotonic() - begin < 10, "it makes way")
    same((rescan()["height"], app.do("accounts", alice), history(app, alice)), (height, accounts, everything), "a rescan")
    way.pause = 0

    # The node hangs. Others wait for a second, and then the connection ends.
    for what in ("words", "close"):
        way.is_open.clear()
        refresh = app.begin("refresh", alice)
        time.sleep(0.3)
        begin = time.monotonic()
        app.do(what, alice)
        check(time.monotonic() - begin < 10, f"{what} while the node hangs")
        way.is_open.set()
        answer = refresh()
        same(answer if what == "close" else answer["height"], {"problem": "Closed"} if what == "close" else height, what)
    app.refuses("Closed", "accounts", alice)

    # When a wallet asks a node for the first time, it says which blocks it knows. That helps to recognize it. So it
    # says much less to a node of others, even to one on the same computer.
    sizes = []
    for is_own_node in (True, False):
        app.do("open", alice, REGTEST, PASSWORD)
        app.do("connect", alice, way.address, None, is_own_node)
        way.requests.clear()
        same(app.do("refresh", alice)["height"], height, "opened again")
        sizes.append(int(re.search(rb"POST /getblocks\.bin .*?Content-Length: (\d+)", b"".join(way.requests), re.S)[1]))
        if is_own_node:
            app.do("close", alice)
    check(sizes[0] > 2 * sizes[1], f"what the node gets to know: {sizes}")

    # The connection ends between two questions or in the middle of one, or the node goes away and comes back.
    way.cut()
    same(app.do("refresh", alice)["height"], height, "after the end of the connection")
    way.swallow = b"POST"
    app.refuses("Connection(reason=UNREACHABLE)", "refresh", alice)
    way.swallow = b""
    same(app.do("refresh", alice)["height"], height, "after lost answers")
    way.target = 9
    way.cut()
    app.refuses("Connection(reason=UNREACHABLE)", "refresh", alice)
    app.refuses("Connection(reason=UNREACHABLE)", "prepare", alice, [[chain.address, 5]], 0, "LOW")
    way.target = port
    same(app.do("refresh", alice)["height"], height, "the node is back")

    # The node gets a payment, but its answer is lost. The app cannot know that, but nothing is paid twice.
    way.pause = 0.2
    payment = app.do("prepare", alice, [[chain.address, 11]], 0, "LOW")
    way.quiet()
    (transaction,) = payment["ids"]
    way.swallow = b"/sendrawtransaction"
    app.refuses(f"NotSent(sent=[], left=[{transaction}]", "send", alice, transaction)
    way.swallow = b""
    app.do("refresh", alice)
    same([one["id"] for one in app.do("history", alice) if one["state"] == "WAITING"], [transaction], "it got there")
    app.do("send", alice, transaction)
    way.quiet()
    way.pause = 0
    (one,) = [one for one in app.do("history", alice) if one["state"] == "WAITING"]
    same((one["id"], one["amount"], one["fee"], one["destinations"]),
         (transaction, 11, payment["fee"], [[chain.address, 11]]), "sent again")
    same(app.do("accounts", alice)[0]["balance"], accounts[0]["balance"] - 11 - payment["fee"], "paid once")
    chain.mine(10)
    same(len([one for one in app.do("history", alice) if one["id"] == transaction]), 1, "one payment")

    # Without a valid certificate, the wallet hears nothing from the node. The library alone would go on with it.
    height = app.do("refresh", alice)["height"]
    chain.mine(1)
    for node in (f"https://127.0.0.1:{port}", f"https://localhost:{port}"):
        app.do("connect", alice, node, None, False)
        app.refuses("Connection(reason=CERTIFICATE)", "refresh", alice)
    onion = f"http://{node_check.ONION}:29744"
    app.do("connect", alice, onion, None, False)
    app.refuses("Connection(reason=NO_PROXY)", "refresh", alice)
    same(app.do("height", alice), height, "height without a connection")
    proxy = node_check.Proxy(port)
    app.do("connect", alice, onion, f"127.0.0.1:{proxy.port}", False)
    same(app.do("refresh", alice)["height"], height + 1, "through a proxy")
    same(set(proxy.asked), {(3, node_check.ONION, 29744)}, "what the proxy was asked for")
    print("node: slow, hanging, gone, back, without a certificate, behind a proxy", flush=True)

# ------------------------------------------------------------------ what is left
def check_remains(app: App, chain: Chain, alice: Path, folder: Path) -> None:
    app.do("close", alice)
    # In the meantime, another wallet does nothing. The library's own thread would ask the node every 10 seconds.
    way, resting = Way(chain.node.port), alice.with_name("copy")
    app.do("open", resting, REGTEST, PASSWORD)
    app.do("connect", resting, way.address, None, False)
    app.do("refresh", resting)
    app.do("prepare all", resting, chain.address, 0, "LOW")
    requests, since = len(way.requests), time.monotonic()
    begin = None
    for number in range(10):
        app.do("open", alice, REGTEST, PASSWORD)
        app.do("connect", alice, f"http://127.0.0.1:{chain.node.port}", None, False)
        app.do("refresh", alice)
        app.do("close", alice)
        end = time.monotonic() + 10   # some threads end a moment later
        while (counts := app.counts()) and begin and time.monotonic() < end:
            if counts[0] <= begin[0] and counts[1] <= begin[1]:
                break
            time.sleep(0.05)
        begin = begin or [count + 2 for count in counts]   # Java has some of its own that come and go
        check(all(now <= most for now, most in zip(counts, begin)), f"threads and files: {counts}, at most {begin}")
    time.sleep(max(0, since + 11 - time.monotonic()))
    same(way.requests[requests:], [], "requests of a wallet that has nothing to do")
    app.do("close", resting)
    same(app.noise, [], "output of the library, or a complaint about JNI")
    same([file.name for file in app.home.iterdir()], [], "files in the home folder")
    rings = {file.relative_to(app.rings).as_posix() for file in app.rings.rglob("*") if file.is_file()}
    same({name.rpartition("/")[2] for name in rings}, {"data.mdb", "lock.mdb"}, "the files with the rings")
    check(all(name.startswith(".shared-ringdb/") for name in rings), f"rings: {rings}")
    same({file.name for file in app.folder.iterdir()}, {"home", "rings", "tmp"}, "what else is there")
    names = {file.name for file in folder.iterdir() if file.is_file()}
    allowed = r"(alice|copy|from keys|from words|testnet|stagenet|watching|x)(\.keys|\.damaged|\.unportable)?"
    same([name for name in names if not re.fullmatch(allowed, name)], [], "the wallets' files")
    print("remains: nothing but the wallets", flush=True)

def check_other_program(app: App, chain: Chain, twin: wallet_check.Wallet, alice: Path, words: list[str]) -> None:
    """A new process opens what the last one has written, and ombre-wallet-rpc can open it as well."""
    address = expected_address(words)[0]
    app.do("open", alice, REGTEST, PASSWORD)
    before = history(app, alice)
    app.do("connect", alice, f"http://127.0.0.1:{chain.node.port}", None, True)
    app.do("refresh", alice)
    same(history(app, alice), before, "the history from the file")
    app.do("set note", alice, before[0][0], TEXT)
    app.do("set password", alice, "another one")
    before = history(app, alice)
    app.do("close", alice)
    app.refuses("WrongPassword", "open", alice, REGTEST, PASSWORD)
    for end in ("", ".keys"):
        shutil.copy(f"{alice}{end}", twin.folder / f"wallets/from the app{end}")
    chain.good("open_wallet", twin, filename="from the app", password="another one")
    same(chain.good("get_address", twin)["address"], address, "the app's wallet in ombre-wallet-rpc")
    same(twin_history(chain, twin), before, "its history there")
    note = [one[10] for one in before if one[10]]
    same(set(note), {TEXT}, "the note")
    chain.good("set_tx_notes", twin, txids=[before[0][0]], notes=["written by ombre-wallet-rpc"])
    chain.good("close_wallet", twin)
    back = alice.with_name("back")
    for end in ("", ".keys"):
        shutil.copy(twin.folder / f"wallets/from the app{end}", f"{back}{end}")
    same(app.do("open", back, REGTEST, "another one")[0], address, "and back in the app")
    same({one[10] for one in history(app, back)} - {""}, {"written by ombre-wallet-rpc"}, "the note of ombre-wallet-rpc")
    app.do("close", back)
    same(app.noise, [], "output of the library, or a complaint about JNI")
    print("other programs can go on with the app's wallets, and the other way round", flush=True)

def find(process: subprocess.Popen, wanted: dict[str, bytes]) -> set[str]:
    """Which of these are somewhere in the memory of a process."""
    found, longest = set(), max(map(len, wanted.values()))
    with open(f"/proc/{process.pid}/maps") as maps, open(f"/proc/{process.pid}/mem", "rb", 0) as memory:
        for line in maps:
            place, rights = line.split()[:2]
            begin, end = (int(number, 16) for number in place.split("-"))
            for start in range(begin, end, 2**24) if "r" in rights else ():
                try:
                    memory.seek(start)
                    part = memory.read(min(end - start, 2**24 + longest))
                except OSError, OverflowError:   # pages that belong to the kernel or to nobody
                    continue
                found |= {name for name, content in wanted.items() if content in part}
    return found

def check_memory(chain: Chain, twin: wallet_check.Wallet, java: str, classpath: str, folder: Path) -> None:
    """A wallet that has been closed leaves no secret behind. This Java never moves what is in its memory. The usual one
    does, and what it leaves at the old place is out of anybody's reach: docs/architecture.md, section 5."""
    with App(java, classpath, folder, ("-Xmx512m", "-XX:+UnlockExperimentalVMOptions", "-XX:+UseEpsilonGC")) as app:
        address, hidden = app.do("use and forget", folder / "forgotten", REGTEST)
        password = bytes(number ^ 0x55 for number in hidden).decode()
        for end in ("", ".keys"):
            shutil.copy(folder / f"forgotten{end}", twin.folder / f"wallets/forgotten{end}")
        chain.good("open_wallet", twin, filename="forgotten", password=password)
        words, view, spend = (chain.good("query_key", twin, key_type=kind)["key"]
                              for kind in ("mnemonic", "view_key", "spend_key"))
        chain.good("close_wallet", twin)
        same((address, view, spend), expected_address(words.split()), "the forgotten wallet")
        try:
            found = find(app.process, {
                "address": address.encode(), "password": password.encode(), "words": " ".join(words.split()[:4]).encode(),
                "view key": view.encode(), "spend key": spend.encode(), "view key, 32 bytes": bytes.fromhex(view),
                "spend key, 32 bytes": bytes.fromhex(spend)})
        except PermissionError:
            print("memory: not checked, because this system lets no program look into another one", flush=True)
            return
        same(found, {"address"}, "what a closed wallet leaves in the memory")   # the address shows that the search works
    print("memory: no password, words or keys after closing", flush=True)

def check_library() -> None:
    def lines(*command: object) -> list[str]:
        return subprocess.run([str(part) for part in command], capture_output=True, text=True, check=True).stdout.splitlines()
    shown = [line.split()[-1] for line in lines("nm", "-D", "--defined-only", LIBRARY)]
    same(shown, ["JNI_OnLoad"], "what the library shows")
    stack = [line.split()[-2] for line in lines("readelf", "-lW", LIBRARY) if "GNU_STACK" in line]
    same(stack, ["RW"], "nothing on the stack can be run as code")   # newer systems refuse to load it otherwise
    print("library: it shows one function", flush=True)

def main() -> None:
    if len(sys.argv) != 4:
        sys.exit("usage: python3.15 tests/bridge_check.py <Ombre's source folder> <Java> <class path>")
    program, java, classpath = Path(sys.argv[1]) / "build/release/bin/ombred", sys.argv[2], sys.argv[3]
    check_library()
    with tempfile.TemporaryDirectory(prefix="bridge-check-", dir=ROOT / "build") as name:
        folder = Path(name)
        wallets = folder / "wallets"
        wallets.mkdir()
        regtest = ("--offline", "--regtest", "--fixed-difficulty", "1")
        with (node_check.Node(program, folder / "node", *regtest) as node,
              wallet_check.Wallet("mainnet", folder / "bank", node.port) as bank,
              wallet_check.Wallet("mainnet", folder / "twin", node.port) as twin):
            chain = Chain(node, bank)
            with App(java, classpath, folder / "app") as app:
                alice, words = check_files(app, chain, wallets)
                check_receiving(app, chain, twin, alice, words)
                sent = check_paying(app, chain, twin, alice)
                check_proofs(app, chain, twin, alice, sent)
                check_watching(app, chain, alice)
                check_node(app, chain, alice)
                check_remains(app, chain, alice, wallets)
            same(app.process.returncode, 0, "how the program ends")
            with App(java, classpath, folder / "app2") as app:
                check_other_program(app, chain, twin, alice, words)
            check_memory(chain, twin, java, classpath, folder / "app3")

if __name__ == "__main__":
    for number in (signal.SIGTERM, signal.SIGHUP):   # so that all programs are stopped and the folder deleted
        signal.signal(number, lambda received, _: sys.exit(128 + received))
    try:
        main()
    except RuntimeError as error:
        sys.exit(f"FAIL {error}")
    print(f"PASS {checks} checks")
