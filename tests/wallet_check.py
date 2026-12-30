#!/usr/bin/env python3.15
# /// script
# requires-python = ">=3.15"
# dependencies = []
# ///
# SPDX-License-Identifier: BSD-3-Clause
#
# Checks tests/vectors.txt with Ombre's own source and wallet. The Kotlin core and tests/reference.py agree on that
# file; this script finds out whether they are right.
#
# First it reads two files of Ombre's source folder:
#   - src/cryptonote_config.h: the first bytes of addresses, ports, decimals and supply, and it calculates the hash of
#     every block 0 from the transaction and the nonce there;
#   - src/mnemonics/english.h: the words of the seeds.
# Then it asks ombre-wallet-rpc, on mainnet, testnet and stagenet, always offline:
#   - for the keys, addresses and subaddresses of wallets restored from their seeds, and for a new wallet's;
#   - for wallets without a seed, whether signatures with the keys are valid for the address. The wallet takes the
#     address that it is given, so its answer alone proves nothing;
#   - which addresses, seeds, amounts and payment links it refuses, and what the others mean to it. Where the core is
#     stricter on purpose, the vectors say that the wallet accepts, and that is checked, too.
#
# The wallets, logs and home folder are in a temporary folder in build/ that is deleted at the end. The wallet listens
# on 127.0.0.1, on a free port from 27000 to 27999, and wants a login, which it gets from its environment. It needs no
# network. One wallet runs at a time and takes about 50 MB of memory. The check takes a minute or two.
#
# Run from the repository folder:
#   python3.15 tests/wallet_check.py [Ombre's source folder, with its programs built]      default: ~/ombre
import sys

if sys.version_info < (3, 15):
    sys.exit(f"wallet_check.py needs Python 3.15 or newer; this is Python {sys.version.split()[0]}.")
import hashlib, http.client, json, os, random, re, secrets, signal, socket, subprocess, tempfile, time
from pathlib import Path

sys.dont_write_bytecode = True
import reference

ROOT = Path(__file__).resolve().parent.parent
OMBRE = Path(sys.argv[1] if len(sys.argv) > 1 else "~/ombre").expanduser()
PROGRAM = OMBRE / "build/release/bin/ombre-wallet-rpc"
OPTIONS = {"mainnet": (), "testnet": ("--testnet",), "stagenet": ("--stagenet",)}
START_LIMIT = REQUEST_LIMIT = 60   # seconds
USER = "check"

checks = 0

def check(ok: bool, what: str) -> None:
    global checks
    if not ok:
        raise RuntimeError(what)
    checks += 1

def same(got: object, expected: object, what: str) -> None:
    check(got == expected, f"{what}\n  got      {got!r}\n  expected {expected!r}")

class Vectors(dict[str, list[list[str]]]):
    """The lines of tests/vectors.txt by their kind, without the kind."""

    def __init__(self) -> None:
        super().__init__()
        for line in reference.VECTORS.read_text().splitlines():
            if not line.startswith("#"):
                kind, *fields = line.split("\t")
                self.setdefault(kind, []).append(fields)

# ------------------------------------------------------------------ Ombre's source
def check_source(vectors: Vectors) -> None:
    text = (OMBRE / "src/cryptonote_config.h").read_text()
    text = text[:text.index("struct config_t")]
    parts = dict(zip(OPTIONS, re.split(r"namespace testnet|namespace stagenet", text)))

    def value(part: str, name: str) -> str:
        found = re.findall(rf"\b{name}\s*=\s*\"?(\w+)\"?;", part)
        check(len(found) == 1, f"cryptonote_config.h: {len(found)} values for {name}")
        return found[0]

    for name, _, *numbers, genesis in vectors["network"]:
        part = parts["mainnet" if name == "regtest" else name]   # get_config() gives FAKECHAIN mainnet's values
        same(numbers, [value(part, key) for key in (
            "CRYPTONOTE_PUBLIC_ADDRESS_BASE58_PREFIX", "CRYPTONOTE_PUBLIC_INTEGRATED_ADDRESS_BASE58_PREFIX",
            "CRYPTONOTE_PUBLIC_SUBADDRESS_BASE58_PREFIX", "P2P_DEFAULT_PORT", "RPC_DEFAULT_PORT")], f"{name}: numbers")
        same(genesis, reference.genesis_hash(value(part, "GENESIS_TX"), int(value(part, "GENESIS_NONCE"))),
             f"{name}: hash of block 0")
    defined = dict(re.findall(r"#define (\w+)\s+(?:\(\(uint64_t\))?(\d+)", text))
    same((int(defined["CRYPTONOTE_DISPLAY_DECIMAL_POINT"]), int(defined["COIN"]), int(defined["MONEY_SUPPLY"])),
         (9, reference.COIN, reference.SUPPLY), "decimals, coin and supply")
    words = re.findall(r'^\s*"([a-z]+)",?$', (OMBRE / "src/mnemonics/english.h").read_text(), re.M)
    same(words, reference.WORDS, "the words of the seeds")
    print(f"source: {len(vectors['network'])} networks and {len(words)} words fit", flush=True)

# ------------------------------------------------------------------ Ombre's wallet
def free_port() -> int:
    for port in random.sample(range(27000, 28000), 1000):   # another test may be looking for one at the same time
        with socket.socket() as s:
            try:
                s.bind(("127.0.0.1", port))
                return port
            except OSError:
                pass
    raise RuntimeError("no free port from 27000 to 27999")

class Wallet:
    """One ombre-wallet-rpc process, which ends with the `with` block. It is offline, or uses the node on port `node`."""

    def __init__(self, network: str, folder: Path, node: int | None = None) -> None:
        self.network, self.folder, self.port = network, folder / network, free_port()
        self.options = (["--daemon-address", f"127.0.0.1:{node}", "--trusted-daemon"] if node else ["--offline"])
        self.password = secrets.token_hex(16)
        self.connection = http.client.HTTPConnection("127.0.0.1", self.port, timeout=REQUEST_LIMIT)
        self.realm, self.nonce, self.count = "", "", 0

    def __enter__(self) -> "Wallet":
        (self.folder / "wallets").mkdir(parents=True)
        self.output = open(self.folder / "output.txt", "wb")
        self.process = subprocess.Popen(
            [PROGRAM, *OPTIONS[self.network], *self.options, "--wallet-dir", self.folder / "wallets",
             "--rpc-bind-ip", "127.0.0.1", "--rpc-bind-port", str(self.port),
             "--shared-ringdb-dir", self.folder / "ringdb", "--log-file", self.folder / "wallet.log"],
            stdin=subprocess.DEVNULL, stdout=self.output, stderr=subprocess.STDOUT,
            env={"HOME": str(self.folder), "PATH": os.environ["PATH"], "RPC_LOGIN": f"{USER}:{self.password}"})
        try:
            self.wait_for_start()
        except BaseException:   # a signal, too, must not leave the wallet behind
            self.__exit__()
            raise
        return self

    def wait_for_start(self) -> None:
        end = time.monotonic() + START_LIMIT
        while True:
            try:
                self.call("get_version")
                return
            except OSError as error:
                self.connection.close()
                if self.process.poll() is not None or time.monotonic() > end:
                    raise RuntimeError(f"ombre-wallet-rpc did not start on port {self.port}: {error}\n"
                                       + (self.folder / "output.txt").read_text(errors="replace")[-2000:])
                time.sleep(0.1)

    def __exit__(self, *_) -> None:
        self.process.terminate()
        try:
            self.process.wait(5)
        except subprocess.TimeoutExpired:
            self.process.kill()
            self.process.wait()
        self.connection.close()
        self.output.close()

    def call(self, method: str, **params) -> dict:
        """The result, or {"error": message}."""
        request = {"jsonrpc": "2.0", "id": "0", "method": method, "params": params}
        body = json.dumps(request, ensure_ascii=False).encode()
        # Ombre's programs tie a login to one TCP connection, so the answer to the challenge must go over the
        # connection that the challenge came from.
        for _ in range(2):
            status, headers, data = self.post(body, self.login())
            if status != 401:
                break
            self.realm = re.search(r'realm="([^"]+)"', headers)[1]
            self.nonce, self.count = re.search(r'algorithm=MD5,.*nonce="([^"]+)"', headers)[1], 0
        if status != 200:
            raise RuntimeError(f"{method}: HTTP status {status}")
        reply = json.loads(data, strict=False)   # it does not escape all control characters in notes and labels
        return reply["result"] if "result" in reply else {"error": reply["error"]["message"]}

    def post(self, body: bytes, headers: dict[str, str]) -> tuple[int, str, bytes]:
        self.connection.request("POST", "/json_rpc", body, {"Content-Type": "application/json", **headers})
        answer = self.connection.getresponse()
        return answer.status, str(answer.headers), answer.read()

    def login(self) -> dict[str, str]:
        """The answer to the wallet's last challenge (HTTP digest login, RFC 7616), if there was one."""
        if not self.nonce:
            return {}
        def md5(*parts: str) -> str:
            return hashlib.md5(":".join(parts).encode()).hexdigest()
        self.count += 1
        count, own = f"{self.count:08x}", secrets.token_hex(8)
        secret, request = md5(USER, self.realm, self.password), md5("POST", "/json_rpc")
        response = md5(secret, self.nonce, count, own, "auth", request)
        return {"Authorization": f'Digest username="{USER}", realm="{self.realm}", nonce="{self.nonce}", '
                                 f'uri="/json_rpc", algorithm=MD5, qop=auth, nc={count}, cnonce="{own}", '
                                 f'response="{response}"'}

    # An empty file name: the wallet stays in memory, and the next one replaces it.
    def restore(self, seed: str) -> dict:
        return self.call("restore_deterministic_wallet", filename="", seed=seed, password="", autosave_current=False)

    def open(self, address: str, view_key: str, spend_key: str) -> dict:
        return self.call("generate_from_keys", filename="", address=address, viewkey=view_key, spendkey=spend_key,
                         password="", autosave_current=False)

    def key(self, kind: str) -> str:
        return self.call("query_key", key_type=kind)["key"]

    def signs_for(self, address: str, kind: str) -> bool:
        """Whether the open wallet's signature with one of its keys is valid for the address."""
        signature = self.call("sign", data="Ombre Android Wallet", signature_type=kind)["signature"]
        result = self.call("verify", data="Ombre Android Wallet", address=address, signature=signature)
        return result.get("good") is True and result.get("signature_type") == kind

    def read_link(self, link: str) -> tuple | None:
        """What a payment link means to the wallet, as reference.read_link() gives it; None if it refuses the link."""
        result = self.call("parse_uri", uri=link)
        if "error" in result:
            return None
        uri = result["uri"]
        return (uri["address"], uri["amount"], uri["recipient_name"], uri["tx_description"],
                result.get("unknown_parameters", []))

def check_wallets(wallet: Wallet, vectors: Vectors, column: int) -> None:
    """Wallets by their seeds or keys, with their subaddresses and integrated addresses."""
    network = wallet.network
    for number, (spend, view, *rest) in enumerate(vectors["wallet"]):
        address, seed = rest[column], rest[3]
        own = [line for line in vectors["subaddress"] if line[0] == spend]
        if network != "mainnet" and not own:   # the networks differ in nothing but the first byte
            continue
        if seed == "-":
            wallet.open(address, view, spend)
            for kind in ("spend", "view"):
                check(wallet.signs_for(address, kind), f"{network}, wallet {number}: the {kind} key does not fit")
        else:
            same(wallet.restore(seed).get("address"), address, f"{network}, wallet {number}: address")
            same((wallet.key("spend_key"), wallet.key("view_key"), wallet.key("mnemonic")), (spend, view, seed),
                 f"{network}, wallet {number}: keys and seed")

        if own:
            made = {(1, 0): wallet.call("create_account"), (2, 0): wallet.call("create_account"),
                    (0, 1): wallet.call("create_address", account_index=0),
                    (0, 2): wallet.call("create_address", account_index=0),
                    (1, 1): wallet.call("create_address", account_index=1)}
        for _, _, account, index, *addresses in own:
            numbers, text = (int(account), int(index)), addresses[column]
            if numbers in made:
                same(made[numbers].get("address"), text, f"{network}, wallet {number}, subaddress {numbers}")
            elif numbers == (49, 199):   # the last one that a new wallet looks out for
                same(wallet.call("get_address_index", address=text).get("index"), {"major": 49, "minor": 199},
                     f"{network}, wallet {number}, subaddress {numbers}")
            check_valid(wallet, text, subaddress=True)
        for _, _, payment_id, *addresses in (line for line in vectors["integrated"] if line[0] == spend):
            text = addresses[column]
            made_address = wallet.call("make_integrated_address", standard_address=address, payment_id=payment_id)
            same(made_address.get("integrated_address"), text, f"{network}, wallet {number}, ID {payment_id}")
            parts = wallet.call("split_integrated_address", integrated_address=text)
            same((parts["standard_address"], parts["payment_id"], parts["is_subaddress"]),
                 (address, payment_id, False), f"{network}, wallet {number}, ID {payment_id}, the other way")
            check_valid(wallet, text, integrated=True)
        check_valid(wallet, address)

    created = wallet.call("create_wallet", filename="new", password="", language="English")
    check("error" not in created, f"{network}: no new wallet: {created}")
    spend, problem = reference.read_seed(wallet.key("mnemonic"))
    same(problem, None, f"{network}: the seed of a new wallet")
    view = reference.hash_to_scalar(reference.scalar(spend))
    same((wallet.key("spend_key"), wallet.key("view_key")),
         (reference.scalar(spend).hex(), reference.scalar(view).hex()), f"{network}: keys of a new wallet")
    same(wallet.call("get_address")["address"], reference.subaddress(network, spend, view, 0, 0),
         f"{network}: address of a new wallet")

def check_valid(wallet: Wallet, address: str, integrated: bool = False, subaddress: bool = False) -> None:
    result = wallet.call("validate_address", address=address)
    same((result["valid"], result["integrated"], result["subaddress"], result["nettype"]),
         (True, integrated, subaddress, wallet.network), f"{wallet.network}: {address}")

def check_refusals(wallet: Wallet, vectors: Vectors) -> None:
    """Addresses that are wrong, among them every bad point as a spend key and as a view key."""
    network = wallet.network
    for other, text, reason, answer in vectors["bad-address"]:
        if other != network:
            continue
        result = wallet.call("validate_address", address=text)
        same(result["valid"], answer == "accepts", f"{network}, {reason}: {text}")
        if reason == "other-network":
            result = wallet.call("validate_address", address=text, any_net_type=True)
            check(result["valid"] and result["nettype"] not in ("", network),
                  f"{text} is of no other network: {result}")
    good = reference.public_key(reference.sample("wallet", 0))
    for point, reason in vectors["bad-point"]:
        for keys in ((bytes.fromhex(point), good), (good, bytes.fromhex(point))):
            text = reference.address(network, 1, *keys)
            same(wallet.call("validate_address", address=text)["valid"], False, f"{network}, {reason}: {text}")

def check_seeds(wallet: Wallet, vectors: Vectors) -> None:
    addresses = {spend: mainnet for spend, _, mainnet, *_ in vectors["wallet"]}
    for text, spend in vectors["seed"]:
        same(wallet.restore(text).get("address"), addresses[spend], f"seed: {text}")
    for text, reason, answer in vectors["bad-seed"]:
        same("error" not in wallet.restore(text), answer == "accepts", f"seed, {reason}: {text}")

def check_links(wallet: Wallet, vectors: Vectors) -> None:
    """Payment links and amounts. The wallet reads and writes amounts nowhere else in decimals."""
    def value(field: str) -> str:
        return "" if field == "-" else field
    for network, address, amount, recipient, description, link in vectors["link"]:
        if network != wallet.network:
            continue
        fields = address, int(value(amount) or 0), value(recipient), value(description)
        same(wallet.read_link(link), (*fields, []), link)
        written = wallet.call("make_uri", address=address, amount=fields[1], recipient_name=fields[2],
                              tx_description=fields[3])["uri"]
        if "%3D" in link and written != link:
            # Up to Ombre's commit 3.18, the wallet leaves = as it is, and then cannot read its own link.
            same((written, wallet.read_link(written)), (link.replace("%3D", "="), None), f"the wallet's {written}")
        else:
            same(written, link, f"the link that the wallet writes for {fields}")
    if wallet.network == "mainnet":
        address = vectors["wallet"][0][2]
        for _, link, *fields in vectors["link-text"]:
            expected = fields[0], int(value(fields[1]) or 0), value(fields[2]), value(fields[3])
            same(wallet.read_link(link), (*expected, [part for part in value(fields[4]).split("&") if part]), link)
        for atomic, exact, short in vectors["amount"]:
            for text in (exact, short):
                same(wallet.read_link(f"ombre:{address}?tx_amount={text}"), (address, int(atomic), "", "", []), text)
            written = wallet.call("make_uri", address=address, amount=int(atomic))["uri"]
            same(written, f"ombre:{address}" + (f"?tx_amount={exact}" if int(atomic) else ""), f"amount {atomic}")
        for text, atomic in vectors["amount-text"]:
            same(wallet.read_link(f"ombre:{address}?tx_amount={text}"), (address, int(atomic), "", "", []), text)
        for text, reason, answer in vectors["bad-amount"]:
            same(wallet.read_link(f"ombre:{address}?tx_amount={text}") is not None, answer == "accepts",
                 f"amount, {reason}: {text!r}")
    for network, link, reason, answer in vectors["bad-link"]:
        if network == wallet.network:
            same(wallet.read_link(link) is not None, answer == "accepts", f"link, {reason}: {link}")

def main() -> None:
    if not PROGRAM.is_file() or not (OMBRE / "src/cryptonote_config.h").is_file():
        sys.exit(f"{OMBRE} is not Ombre's source folder with its programs built in build/release/bin")
    vectors = Vectors()
    check_source(vectors)
    (ROOT / "build").mkdir(exist_ok=True)
    with tempfile.TemporaryDirectory(prefix="wallet-check-", dir=ROOT / "build") as folder:
        for column, network in enumerate(OPTIONS):
            before = checks
            with Wallet(network, Path(folder)) as wallet:
                check_wallets(wallet, vectors, column)
                check_refusals(wallet, vectors)
                check_links(wallet, vectors)
                if network == "mainnet":
                    check_seeds(wallet, vectors)
                status, _, _ = wallet.post(b"{}", {})
                same(status, 401, f"{network}: a request without the login")
            print(f"{network}: {checks - before} answers of ombre-wallet-rpc fit", flush=True)

if __name__ == "__main__":
    for number in (signal.SIGTERM, signal.SIGHUP):   # so that the wallet is stopped and the folder deleted
        signal.signal(number, lambda received, _: sys.exit(128 + received))
    try:
        main()
    except RuntimeError as error:
        sys.exit(f"FAIL {error}")
    print(f"PASS {checks} checks")
