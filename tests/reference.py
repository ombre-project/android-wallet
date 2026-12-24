#!/usr/bin/env python3.15
# /// script
# requires-python = ">=3.15"
# dependencies = []
# ///
# SPDX-License-Identifier: BSD-3-Clause
#
# A second implementation of what core/ does, written from docs/architecture.md and Ombre's source in plain Python:
# keys, addresses, seeds, amounts and payment links. It shares no code with the Kotlin core, and it calculates the
# constants that the core has as tables. It is slow and does not protect secrets, so it is only for tests.
#
# Both implementations check the same file, tests/vectors.txt:
#   - this script computes every value in the file again and compares it;
#   - VectorsTest.kt does the same with the Kotlin core;
#   - tests/wallet_check.py asks Ombre's own wallet about the same lines.
#
# Run from the repository folder:
#   python3.15 tests/reference.py             checks tests/vectors.txt (a few seconds)
#   python3.15 tests/reference.py --write     writes tests/vectors.txt again; the result is always the same
import sys

if sys.version_info < (3, 15):
    sys.exit(f"reference.py needs Python 3.15 or newer; this is Python {sys.version.split()[0]}.")
import hashlib, re, struct, zlib
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
VECTORS = ROOT / "tests" / "vectors.txt"
WORDS_FILE = ROOT / "core/src/main/kotlin/cash/ombre/wallet/core/SeedWords.kt"
WORDS_SHA256 = "998df55cb16d2318130c5cf7e9d4408247c8c4674935ee6e07d53f2f00ccf19b"   # of Ombre's english.h, one per line

# ------------------------------------------------------------------ Keccak-256
# The original Keccak padding (0x01). hashlib's sha3_256 is a different hash: it pads with 0x06.
LANE = 2**64 - 1

def round_constants() -> list[int]:
    """The 24 constants, from the shift register that defines them."""
    constants, register = [], 1
    for _ in range(24):
        constant = 0
        for j in range(7):
            if register & 1:
                constant |= 1 << (2**j - 1)
            register = register << 1 ^ (0x171 if register & 0x80 else 0)
        constants.append(constant)
    return constants

ROUND_CONSTANTS = round_constants()

def rotate(lane: int, bits: int) -> int:
    bits %= 64
    return (lane << bits | lane >> (64 - bits)) & LANE

def permute(a: list[list[int]]) -> list[list[int]]:
    for constant in ROUND_CONSTANTS:
        c = [a[x][0] ^ a[x][1] ^ a[x][2] ^ a[x][3] ^ a[x][4] for x in range(5)]
        a = [[a[x][y] ^ c[x - 1] ^ rotate(c[(x + 1) % 5], 1) for y in range(5)] for x in range(5)]
        b = [[0] * 5 for _ in range(5)]
        b[0][0] = a[0][0]
        x, y = 1, 0
        for step in range(24):
            b[y][(2 * x + 3 * y) % 5] = rotate(a[x][y], (step + 1) * (step + 2) // 2)
            x, y = y, (2 * x + 3 * y) % 5
        a = [[b[x][y] ^ (~b[(x + 1) % 5][y] & b[(x + 2) % 5][y] & LANE) for y in range(5)] for x in range(5)]
        a[0][0] ^= constant
    return a

def keccak256(data: bytes) -> bytes:
    rate = 136
    padded = bytearray(data + b"\x01" + bytes(-(len(data) + 1) % rate))
    padded[-1] |= 0x80
    a = [[0] * 5 for _ in range(5)]
    for start in range(0, len(padded), rate):
        for i, lane in enumerate(struct.unpack_from("<17Q", padded, start)):
            a[i % 5][i // 5] ^= lane
        a = permute(a)
    return struct.pack("<4Q", *(a[i][0] for i in range(4)))

# ------------------------------------------------------------------ Ed25519, in plain (x, y) coordinates
P = 2**255 - 19
L = 2**252 + 27742317777372353535851937790883648493
D = -121665 * pow(121666, -1, P) % P
NEUTRAL = (0, 1)
type Point = tuple[int, int]

def add(a: Point, b: Point) -> Point:
    (x1, y1), (x2, y2) = a, b
    k = D * x1 * x2 * y1 * y2 % P
    return (x1 * y2 + y1 * x2) * pow(1 + k, -1, P) % P, (y1 * y2 + x1 * x2) * pow(1 - k, -1, P) % P

def multiply(n: int, point: Point) -> Point:
    result = NEUTRAL
    while n:
        if n & 1:
            result = add(result, point)
        point, n = add(point, point), n >> 1
    return result

def encode(point: Point) -> bytes:
    return (point[1] | (point[0] & 1) << 255).to_bytes(32, "little")

def solve_x(y: int, sign: int) -> int | None:
    """The x with the given lowest bit for which (x, y) is on the curve, or None."""
    square = (y * y - 1) * pow(D * y * y + 1, -1, P) % P
    x = pow(square, (P + 3) // 8, P)
    if x * x % P != square:
        x = x * pow(2, (P - 1) // 4, P) % P
    if x * x % P != square:
        return None
    return -x % P if x & 1 != sign else x

def decode(data: bytes) -> Point | None:
    """The point that Ombre's core accepts as a key in an address, or None (check_address in its source)."""
    number = int.from_bytes(data, "little")
    y, sign = number & 2**255 - 1, number >> 255
    if y >= P or (x := solve_x(y, sign)) is None or encode((x, y)) != data:
        return None
    return (x, y) if (x, y) != NEUTRAL and multiply(L, (x, y)) == NEUTRAL else None

BASE = (solve_x(4 * pow(5, -1, P) % P, 0), 4 * pow(5, -1, P) % P)

def scalar(n: int) -> bytes:
    return n.to_bytes(32, "little")

def hash_to_scalar(data: bytes) -> int:
    return int.from_bytes(keccak256(data), "little") % L

def public_key(secret: int) -> bytes:
    return encode(multiply(secret, BASE))

# ------------------------------------------------------------------ Networks
NETWORKS = {   # nettype, first bytes of standard, integrated and subaddresses, P2P port, RPC port, nonce of block 0
    "mainnet": ("mainnet", 7, 8, 13, 19743, 19744, 10000),
    "testnet": ("testnet", 85, 86, 91, 29743, 29744, 10001),
    "stagenet": ("stagenet", 109, 110, 115, 39743, 39744, 10002),
    "regtest": ("fakechain", 7, 8, 13, 19743, 19744, 10000),
}
PUBLIC_NETWORKS = ("mainnet", "testnet", "stagenet")
GENESIS_TX = ("013c01ff00018090dfc04a028130f91ac529e0fc9813944348461b1446de347c70b5f92417e1305542c4d029"
              "2101af1585be58279f0302c44b0930dff687a9677b247f170eedd91486e554b057aa")

def genesis_hash(transaction: str, nonce: int) -> str:
    """The hash of a block 0: versions 1 and 0, time 0, no block before it, and one transaction of version 1."""
    header = bytes([1, 0, 0]) + bytes(32) + nonce.to_bytes(4, "little")
    blob = header + keccak256(bytes.fromhex(transaction)) + bytes([1])
    return keccak256(bytes([len(blob)]) + blob).hex()

# ------------------------------------------------------------------ Addresses
DIGITS = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"
TEXT_SIZES = (0, 2, 3, 5, 6, 7, 9, 10, 11)

def base58(data: bytes) -> str:
    text = ""
    for start in range(0, len(data), 8):
        block = data[start:start + 8]
        number, digits = int.from_bytes(block, "big"), ""
        for _ in range(TEXT_SIZES[len(block)]):
            number, digit = divmod(number, 58)
            digits = DIGITS[digit] + digits
        text += digits
    return text

def unbase58(text: str) -> bytes | None:
    data = b""
    for start in range(0, len(text), 11):
        block = text[start:start + 11]
        if len(block) not in TEXT_SIZES or not set(block) <= set(DIGITS):
            return None
        number, size = 0, TEXT_SIZES.index(len(block))
        for digit in block:
            number = number * 58 + DIGITS.index(digit)
        if number >= 256**size:
            return None
        data += number.to_bytes(size, "big")
    return data

def with_checksum(body: bytes) -> str:
    return base58(body + keccak256(body)[:4])

def address(network: str, kind: int, spend: bytes, view: bytes, payment_id: bytes = b"") -> str:
    """kind: 1 for a standard address, 2 for an integrated one, 3 for a subaddress."""
    return with_checksum(bytes([NETWORKS[network][kind]]) + spend + view + payment_id)

def address_problem(text: str, network: str) -> str | None:
    data = unbase58(text)
    if data is None or len(data) <= 4:
        return "format"
    body = data[:-4]
    if keccak256(body)[:4] != data[-4:]:
        return "checksum"
    if body[0] not in NETWORKS[network][1:4]:
        ours = any(body[0] in values[1:4] for values in NETWORKS.values())
        return "other-network" if ours else "other-coin"
    if len(body) != (73 if body[0] == NETWORKS[network][2] else 65):
        return "format"
    return "keys" if decode(body[1:33]) is None or decode(body[33:65]) is None else None

def subaddress(network: str, spend: int, view: int, account: int, index: int) -> str:
    if account == index == 0:
        return address(network, 1, public_key(spend), public_key(view))
    offset = hash_to_scalar(b"SubAddr\0" + scalar(view) + struct.pack("<II", account, index))
    point = add(multiply(spend, BASE), multiply(offset, BASE))
    return address(network, 3, encode(point), encode(multiply(view, point)))

# ------------------------------------------------------------------ Seeds
WORDS = re.search(r'TEXT = """(.*?)"""', WORDS_FILE.read_text(), re.S)[1].split()
N = len(WORDS)
NUMBERS = {word[:3]: number for number, word in enumerate(WORDS)}

def check_word(numbers: list[int]) -> int:
    return numbers[zlib.crc32("".join(WORDS[n][:3] for n in numbers).encode()) % len(numbers)]

def seed_of(data: bytes) -> str:
    """The 25 words of any 32 bytes."""
    numbers = []
    for value in struct.unpack("<8I", data):
        a = value % N
        b = (value // N + a) % N
        numbers += [a, b, (value // N // N + b) % N]
    return " ".join(WORDS[n] for n in numbers + [check_word(numbers)])

def read_seed(text: str) -> tuple[int | None, str | None]:
    """(spend key, None) or (None, problem)"""
    words = re.sub("[A-Z]", lambda letter: letter[0].lower(), text).split()   # str.lower() changes more than A to Z
    if len(words) != 25:
        return None, f"word-count:{len(words)}"
    numbers = []
    for position, word in enumerate(words, 1):
        number = NUMBERS.get(word[:3])
        if number is None or not WORDS[number].startswith(word):
            return None, f"unknown-word:{position}"
        numbers.append(number)
    if numbers.pop() != check_word(numbers):
        return None, "checksum"
    data = b""
    for a, b, c in zip(*[iter(numbers)] * 3):
        value = a + (b - a) % N * N + (c - b) % N * N * N
        if value >= 2**32:
            return None, "value"
        data += value.to_bytes(4, "little")
    spend = int.from_bytes(data, "little") % L
    return (spend, None) if spend else (None, "value")

# ------------------------------------------------------------------ Amounts
COIN = 10**9
SUPPLY = 10**9 * COIN

def exact(atomic: int) -> str:
    return f"{atomic // COIN}.{atomic % COIN:09}"

def short(atomic: int) -> str:
    return exact(atomic).rstrip("0").rstrip(".")

def read_amount(text: str) -> tuple[int | None, str | None]:
    """(atomic units, None) or (None, problem)"""
    match = re.fullmatch(r"\s*([0-9]*)(?:\.([0-9]*))?\s*", text)
    if match is None or not (match[1] or match[2]):
        return None, "format"
    whole, decimals = match[1] or "0", (match[2] or "").rstrip("0")
    if len(decimals) > 9:
        return None, "too-precise"
    atomic = int(whole) * COIN + int(decimals.ljust(9, "0"))
    return (atomic, None) if atomic <= SUPPLY else (None, "too-large")

# ------------------------------------------------------------------ Payment links
def escape(text: str) -> str:
    keep = set(range(33, 123)) - set(b"\"<>%\\^[]`+$,@:;!#&=")
    return "".join(chr(byte) if byte in keep else f"%{byte:02X}" for byte in text.encode())

def unescape(text: str) -> str:
    """Reads from left to right: % and the next two characters, whether they are hex digits or not."""
    def replace(match: re.Match[bytes]) -> bytes:
        digits = match[0][1:]
        return bytes.fromhex(digits.decode()) if re.fullmatch(rb"[0-9a-fA-F]{2}", digits) else match[0]
    return re.sub(rb"%..", replace, text.encode(), flags=re.S).decode(errors="replace")

def link(where: str, atomic: int | None, recipient: str, description: str) -> str:
    parts = ([f"tx_amount={exact(atomic)}"] if atomic else []) + [
        f"{name}={escape(text)}" for name, text in (("recipient_name", recipient), ("tx_description", description))
        if text]
    return f"ombre:{where}" + ("?" + "&".join(parts) if parts else "")

def read_link(text: str, network: str) -> tuple[tuple | None, str | None]:
    """((address, atomic units or None, recipient, description, unknown parts), None) or (None, problem)"""
    if not text.startswith("ombre:"):
        return None, "scheme"
    where, _, query = text.removeprefix("ombre:").partition("?")
    if problem := address_problem(where, network):
        return None, f"address:{problem}"
    parts = [part.split("=") for part in query.split("&")] if query else []
    if any(len(part) != 2 for part in parts) or len({part[0] for part in parts}) != len(parts):
        return None, "part"
    values = {name: value for name, value in parts}
    if "tx_payment_id" in values:
        return None, "payment-id"
    atomic = None
    if "tx_amount" in values:
        atomic, problem = read_amount(values["tx_amount"])
        if problem:
            return None, f"amount:{problem}"
    known = ("tx_amount", "recipient_name", "tx_description")
    unknown = [f"{name}={value}" for name, value in values.items() if name not in known]
    return (where, atomic, unescape(values.get("recipient_name", "")), unescape(values.get("tx_description", "")),
            unknown), None

# ------------------------------------------------------------------ The vectors
HEADER = """\
# Test vectors for core/. tests/reference.py wrote this file and checks it; the Kotlin core checks it too
# (VectorsTest.kt), and so does Ombre's own wallet (tests/wallet_check.py). Every key and seed in it is public: never
# use one for real money.
#
# One vector per line, fields separated by tabs. Keys and points are 32 little-endian bytes in hex digits, amounts are
# in atomic units (1 OMB is 10^9), and - stands for nothing.
#   network <name> <nettype> <first byte of a standard address, an integrated one, a subaddress> <P2P port> <RPC port>
#           <hash of block 0>
#   reduce <32 bytes> <the same modulo L>
#   secret <private key> <public key>
#   bad-secret <32 bytes> <reason>
#   bad-point <32 bytes> <reason>
#   wallet <spend key> <view key> <mainnet address> <testnet address> <stagenet address> <seed, or - if the view key
#          does not follow from the spend key>
#   subaddress <spend key> <view key> <account> <index> <mainnet address> <testnet address> <stagenet address>
#   integrated <spend key> <view key> <payment ID> <mainnet address> <testnet address> <stagenet address>
#   seed <another way to write a seed> <spend key>
#   amount <atomic units> <with 9 decimals> <with no more than it needs>
#   amount-text <text> <atomic units>
#   link <network> <address> <amount> <recipient> <description> <the link for them>
#   link-text <network> <another link> <address> <amount> <recipient> <description> <unknown parts>
# Input that the core refuses, and the reason. The last field says what Ombre's own wallet does with it: it refuses it
# too, or it accepts it, where this core is stricter on purpose.
#   bad-address <network> <text> <reason> <refuses|accepts>
#   bad-seed <text> <reason> <refuses|accepts>
#   bad-amount <text> <reason> <refuses|accepts>
#   bad-link <network> <text> <reason> <refuses|accepts>
"""

# Test wallets from Ombre's own tests (tests/ombre/commit-3.12b-check.py), which compare them with the real wallet:
# spend key, view key, mainnet address.
OMBRE_WALLETS = (
    ("06275b735fc5f0a161bf7ad8fd329d0d97c7af986438e062f65b343aadd88401",
     "6ac76b122811e1bf0c86b03b0404dde2aba02d34c337faf6f6369c55631a4703",
     "2EsaHd6Ms1GaLQXRMXP3BRG9NfeSLRM9KhrwSqNXpJQ1KfWDpuzn5P8Q7w5hWGAxh3fbVVVWUZRjAJDc8LQbMdHgEEJhRMH"),
    ("79aa866cd168bb19ca02c87f7841593c7ef7789cd063191f3c91d5a17e153f03",
     "0a4559cbed7f7d1ee03ddbb4a13b35be2a06c02ba8202257afa71fa806c59204",
     "2CnXqerUyPCLffSbJFfSVC5nXo28L5tVWUpqDi4DR2sEFmetPGJBT1vi4wgv8Z1zMUDFVyM1fjxtLWbrZWK85uvxVZzqJFE"),
    ("64918950b2ccc42497090c09927648fe184b1bb6d898c47802f6063544c7070a",
     "fef79b7b27448b65c5eeb807269d7d660481f902551c1816c1a21f0017cea307",
     "2KexEMesrjK1132CNH8j9JYorpTtzc5aQcGe5NAWt4Cj6s9znfzo44gWw3BShQpqUXBG5vo5UXLViXQfsgo3KR5fFMPaohD"),
)

# The wallet of Monero's own tests (tests/functional_tests/wallet.py in its source): the seed, the spend key, the view
# key, and the addresses 0 and 1 of account 0, 0 and 1 of account 1, and 0 of account 2.
MONERO_SEED = ("velvet lymph giddy number token physics poetry unquoted nibs useful sabotage limits benches lifestyle "
               "eden nitrogen anvil fewest avoid batch vials washing fences goat unquoted")
MONERO_KEYS = ("148d78d2aba7dbca5cd8f6abcfb0b3c009ffbdbea1ff373d50ed94d78286640e",
               "49774391fa5e8d249fc2c5b45dadef13534bf2483dede880dac88f061e809100")
MONERO_ADDRESSES = (
    "42ey1afDFnn4886T7196doS9GPMzexD9gXpsZJDwVjeRVdFCSoHnv7KPbBeGpzJBzHRCAs9UxqeoyFQMYbqSWYTfJJQAWDm",
    "84QRUYawRNrU3NN1VpFRndSukeyEb3Xpv8qZjjsoJZnTYpDYceuUTpog13D7qPxpviS7J29bSgSkR11hFFoXWk2yNdsR9WF",
    "82pP87g1Vkd3LUMssBCumk3MfyEsFqLAaGDf6oxddu61EgSFzt8gCwUD4tr3kp9TUfdPs2CnpD7xLZzyC1Ei9UsW3oyCWDf",
    "87qyoPVaEcWikVBmG1TaP1KumZ3hB3Q5f4wZRjuppNdwYjWzs2RgbLYQgtpdu2YdoTT3EZhiUGaPJQt2FsykeFZbCtaGXU4",
    "8Bdb75y2MhvbkvaBnG7vYP6DCNneLWcXqNmfPmyyDkavAUUgrHQEAhTNK3jEq69kGPDrd3i5inPivCwTvvA12eQ4SJk9iyy")

def sample(name: str, i: int) -> int:
    """Number i of a fixed, random-looking series from 1 to L - 1."""
    return int.from_bytes(keccak256(f"Ombre Android Wallet test vector {name} {i}".encode()), "big") % (L - 1) + 1

def small_order_points() -> list[Point]:
    """The 8 points whose order divides 8, the neutral one first."""
    y = 2
    while (x := solve_x(y, 0)) is None or multiply(4, multiply(L, (x, y))) == NEUTRAL:
        y += 1
    generator = multiply(L, (x, y))
    return [multiply(i, generator) for i in range(8)]

def bad_points() -> list[tuple[bytes, str]]:
    good, small = multiply(sample("point", 0), BASE), small_order_points()
    points = [(encode(point), f"small-order-{i}") for i, point in enumerate(small)]
    points += [(encode(add(good, point)), f"good-plus-small-order-{i}") for i, point in enumerate(small[1:], 1)]
    points += [(scalar(y | sign << 255), f"y-is-p+{y - P}-sign-{sign}") for y in range(P, 2**255) for sign in (0, 1)]
    points += [(scalar(y | 1 << 255), f"negative-zero-x-at-y-{name}") for y, name in ((1, "1"), (P - 1, "p-1"))]
    off_curve = [y for y in range(2, 40) if solve_x(y, 0) is None][:8]
    return points + [(scalar(y), "not-on-the-curve") for y in off_curve]

def address_vectors(spend_key: int, view_key: int) -> list[tuple]:
    """Addresses that are refused, each with its reason and with what Ombre's own wallet does."""
    spend, view, payment_id = public_key(spend_key), public_key(view_key), bytes(range(8))
    good = address("mainnet", 1, spend, view)
    texts = [("mainnet", text) for text in (
        "", "2", "22", "ombre", "alice@ombre.cash", "0" + good[1:], good[:40] + "O" + good[41:],
        good[:50] + "I" + good[51:], good[:-1] + "l", good + " ", " " + good, good[:-3], good[:-4], good + "1111",
        good[:11] + "z" * 11 + good[22:],
        good[:-1] + ("H" if good[-1] != "H" else "J"), good[0] + ("F" if good[1] != "F" else "G") + good[2:],
        good[:30] + good[31] + good[30] + good[32:], good[:-1], good[:20] + good[21:], good + "1", good.lower(),
        with_checksum(b""), *MONERO_ADDRESSES[:2])]
    texts += [(network, address(other, kind, spend, view, payment_id if kind == 2 else b""))
              for network in PUBLIC_NETWORKS for other in PUBLIC_NETWORKS if other != network for kind in (1, 2, 3)]
    for network in PUBLIC_NETWORKS:   # the checksum is right in all of these
        first = [bytes([NETWORKS[network][kind]]) for kind in (1, 2, 3)]
        bodies = [first[0] + spend + view + payment_id, first[1] + spend + view, first[2] + spend + view + payment_id,
                  first[0] + spend + view[:-1], first[0] + spend + view + b"\0", first[1] + spend + view + bytes(7),
                  first[0], first[0] + spend, bytes([first[0][0] | 0x80, 0]) + spend + view, b"\x80" * 65, b"\x80"]
        texts += [(network, with_checksum(body)) for body in bodies]
    bad = {reason: point for point, reason in bad_points()}
    for i, reason in enumerate(("small-order-0", "small-order-1", "small-order-4", "good-plus-small-order-3",
                                "y-is-p+0-sign-0", "y-is-p+1-sign-0", "negative-zero-x-at-y-1", "not-on-the-curve")):
        network = PUBLIC_NETWORKS[i % 3]
        texts += [(network, address(network, 1, bad[reason], view)), (network, address(network, 3, spend, bad[reason])),
                  (network, address(network, 2, bad[reason], bad[reason], payment_id))]
    lines = [("bad-address", network, text, address_problem(text, network), "refuses") for network, text in texts]
    # The form from before Base58, which no wallet shows any more: version 0, the keys, and the sum of all bytes.
    old = b"\0" + spend + view
    old = (old + bytes([sum(old) % 256])).hex()
    lines.append(("bad-address", "mainnet", old, address_problem(old, "mainnet"), "accepts"))
    return lines

def seed_vectors(spend: int) -> list[tuple]:
    seed = seed_of(scalar(spend))
    words = seed.split()
    lines = [("seed", text, scalar(spend).hex()) for text in (
        seed.upper(), seed.title(), "  " + seed.replace(" ", "   ") + " ", " ".join(word[:3] for word in words),
        " ".join(word[:4] for word in words), seed_of(scalar(spend + L)), seed_of(scalar(spend + 14 * L)))]
    def text(changes: dict[int, str]) -> str:
        return " ".join(changes.get(i, word) for i, word in enumerate(words))
    too_large = [N - 1, N - 2, N - 3] + [NUMBERS[word[:3]] for word in words[3:24]]   # 1626^3 - 1 in the first three
    too_large.append(check_word(too_large))
    longer = next(i for i, word in enumerate(words) if len(word) > 4)
    def neighbour(i: int) -> str:
        return WORDS[(NUMBERS[words[i][:3]] + 1) % N]
    # The last word picks one of 24, so one mistake in 24 goes unnoticed. These are the first that do not.
    swapped = next(seed for i in range(23) if read_seed(seed := text({i: words[i + 1], i + 1: words[i]}))[1])
    changed = next(seed for i in range(24) if read_seed(seed := text({i: neighbour(i)}))[1])
    for wallet, seed in (
            ("refuses", ""), ("refuses", words[0]), ("accepts", " ".join(words[:24])),
            ("refuses", " ".join(words[:12])), ("refuses", " ".join(words[:13])),
            ("refuses", " ".join(words + words[:1])),
            ("refuses", text({0: "ab"})), ("refuses", text({4: "xyz"})), ("refuses", text({24: "ombre"})),
            ("refuses", text({2: "caf\u00e9"})), ("refuses", text({2: "\u212ait"})), ("refuses", text({7: "12"})),
            ("accepts", text({longer: words[longer] + "s"})), ("accepts", text({longer: words[longer][:-1] + "q"})),
            ("refuses", swapped), ("refuses", changed), ("refuses", text({24: neighbour(24)})),
            ("refuses", " ".join(WORDS[n] for n in too_large)), ("accepts", seed_of(scalar(L))),
            ("accepts", seed_of(bytes(32)))):
        key, problem = read_seed(seed)
        assert key is None, seed
        lines.append(("bad-seed", seed, problem, wallet))
    return lines

def amount_vectors() -> list[tuple]:
    lines = [("amount", str(n), exact(n), short(n)) for n in (
        0, 1, 9, 10, 100, 999_999_999, COIN, COIN + 1, 1_500_000_000, 10 * COIN, 123_456_789_012_345_678,
        2**53, 2**53 + 1, SUPPLY - 1, SUPPLY)]
    for text in ("1", "1.", ".5", "0.5", "00001", "1.50", "1.5000000000", "0", "0.0", ".0", "0.000000001",
                 "1.0000000000000000000000", " 1 ", "1000000000", "1000000000.000000000", "999999999.999999999"):
        lines.append(("amount-text", text, str(read_amount(text)[0])))
    for wallet, text in (
            ("refuses", ""), ("refuses", "."), ("refuses", " "), ("refuses", "1,5"), ("refuses", "1 000"),
            ("refuses", "1_000"), ("refuses", "-1"), ("refuses", "+1"), ("refuses", "1e3"), ("refuses", "0x10"),
            ("refuses", "1.2.3"), ("refuses", "1. 5"), ("refuses", "\u0661"), ("refuses", "\u06f1\u06f2"),
            ("refuses", "\uff11"), ("refuses", "1\u066b5"), ("refuses", "1 OMB"), ("refuses", "NaN"),
            ("refuses", "1.0000000001"), ("refuses", "0.0000000005"), ("accepts", "1000000000.000000001"),
            ("accepts", "18446744073.709551615"), ("refuses", "18446744073.709551616"), ("refuses", "9" * 40)):
        atomic, problem = read_amount(text)
        assert atomic is None, text
        lines.append(("bad-amount", text, problem, wallet))
    return lines

def link_vectors(spend: int, view: int) -> list[tuple]:
    def field(value: object) -> str:
        return "-" if value in (None, "", []) else str(value)
    lines, where = [], {network: subaddress(network, spend, view, 0, 1) for network in PUBLIC_NETWORKS}
    main, own = where["mainnet"], (public_key(spend), public_key(view))
    for network, to, atomic, recipient, description in (
            ("mainnet", main, None, "", ""), ("mainnet", main, 1, "", ""), ("mainnet", main, SUPPLY, "", ""),
            ("testnet", where["testnet"], 1_500_000_000, "Alice", ""),
            ("stagenet", where["stagenet"], None, "", "Rent for May"),
            ("mainnet", address("mainnet", 1, *own), 250 * COIN, "Caf\u00e9 M\u00fcller", "2 coffees"),
            ("mainnet", address("mainnet", 2, *own, bytes(range(8))), 42, "Shop", "Order #7"),
            ("mainnet", main, 5 * COIN, "100% & more", "a+b, c;d: \"e\" <f> [g] {h} |i| ~j~ `k` ^l^ \\m\\ $n @o !p"),
            ("mainnet", main, None, "?/.-_()*'", "\u0639\u0644\u06cc \U0001f680 \u20ac"),
            ("mainnet", main, 7, "a=b", "1+1=2"), ("mainnet", main, None, "%41 %zz %", "")):
        text = link(to, atomic, recipient, description)
        assert read_link(text, network) == ((to, atomic, recipient, description, []), None), text
        lines.append(("link", network, to, field(atomic), field(recipient), field(description), text))
    long_id, short_id = "0123456789abcdef" * 4, "0123456789abcdef"
    for query in ("?", "?tx_amount=0", "?tx_amount=1", "?tx_amount=.5", "?tx_amount= 2 ", "?recipient_name=",
                  "?recipient_name=A B", "?recipient_name=A+B", "?recipient_name=Caf%c3%a9", "?recipient_name=100%",
                  "?recipient_name=%zz", "?recipient_name=%%41", "?recipient_name=%4", "?recipient_name=a?b/c",
                  "?tx_description=x&tx_amount=3&recipient_name=y", "?color=blue", "?color=blue&tx_amount=4&size=%20",
                  "?TX_AMOUNT=5", "?=x", "?color="):
        (to, atomic, recipient, description, unknown), problem = read_link(f"ombre:{main}{query}", "mainnet")
        lines.append(("link-text", "mainnet", f"ombre:{main}{query}", to, field(atomic), field(recipient),
                      field(description), field("&".join(unknown))))
    for wallet, network, text in (
            ("refuses", "mainnet", ""), ("refuses", "mainnet", "ombre"), ("refuses", "mainnet", main),
            ("refuses", "mainnet", f"monero:{main}"), ("refuses", "mainnet", f"OMBRE:{main}"),
            ("refuses", "mainnet", f" ombre:{main}"), ("refuses", "mainnet", "ombre:"),
            ("refuses", "mainnet", f"ombre://{main}"), ("refuses", "mainnet", f"ombre: {main}"),
            ("refuses", "mainnet", f"ombre:{main[:-1]}"), ("refuses", "mainnet", "ombre:?tx_amount=1"),
            ("refuses", "mainnet", f"ombre:{where['testnet']}"), ("refuses", "stagenet", f"ombre:{main}?tx_amount=1"),
            ("refuses", "mainnet", f"ombre:{MONERO_ADDRESSES[0]}"), ("refuses", "mainnet", f"ombre:{main}?&"),
            ("refuses", "mainnet", f"ombre:{main}?tx_amount"), ("refuses", "mainnet", f"ombre:{main}?tx_amount=1&"),
            ("refuses", "mainnet", f"ombre:{main}?recipient_name=a=b"),
            ("refuses", "mainnet", f"ombre:{main}?tx_amount=1&tx_amount=1"),
            ("refuses", "mainnet", f"ombre:{main}?color=blue&color=red"),
            ("refuses", "mainnet", f"ombre:{main}?tx_amount="), ("refuses", "mainnet", f"ombre:{main}?tx_amount=1,5"),
            ("refuses", "mainnet", f"ombre:{main}?tx_amount=%31"),
            ("refuses", "mainnet", f"ombre:{main}?tx_amount=0.0000000001"),
            ("accepts", "mainnet", f"ombre:{main}?tx_amount=1000000001"),
            ("accepts", "mainnet", f"ombre:{main}?tx_payment_id={long_id}"),
            ("refuses", "mainnet", f"ombre:{main}?tx_payment_id={short_id}"),
            ("refuses", "mainnet", f"ombre:{main}?tx_payment_id=12")):
        found, problem = read_link(text, network)
        assert found is None, text
        lines.append(("bad-link", network, text, problem, wallet))
    return lines

def vector_lines() -> list[str]:
    lines: list[tuple] = []
    for name, values in NETWORKS.items():
        lines.append(("network", name, *map(str, values[:-1]), genesis_hash(GENESIS_TX, values[-1])))

    numbers = {0, 1, 255, 256, 2**252 - 1, 2**252, 2**252 + 1, 2**255 - 1, 2**255, 2**256 - 1}
    numbers |= {k * L + offset for k in range(1, 16) for offset in (-1, 0, 1)}
    numbers |= {int.from_bytes(keccak256(f"reduce {i}".encode()), "little") for i in range(40)}
    lines += [("reduce", scalar(n).hex(), scalar(n % L).hex()) for n in sorted(numbers)]
    secrets = [1, 2, 3, 2**251, L - 2, L - 1] + [sample("secret", i) for i in range(24)]
    lines += [("secret", scalar(n).hex(), public_key(n).hex()) for n in secrets]
    lines += [("bad-secret", scalar(n).hex(), reason) for n, reason in (
        (0, "zero"), (L, "L"), (L + 1, "L+1"), (2 * L, "2L"), (2**255 - 1, "2^255-1"), (2**255, "2^255"),
        (2**256 - 1, "2^256-1"))]
    lines += [("bad-point", point.hex(), reason) for point, reason in bad_points()]

    wallets = [tuple(int.from_bytes(bytes.fromhex(key), "little") for key in keys[:2]) for keys in OMBRE_WALLETS]
    spend_keys = [1, L - 1] + [sample("wallet", i) for i in range(4)]
    wallets += [(spend, hash_to_scalar(scalar(spend))) for spend in spend_keys]
    for spend, view in wallets:
        keys = scalar(spend).hex(), scalar(view).hex()
        own = public_key(spend), public_key(view)
        seed = seed_of(scalar(spend)) if view == hash_to_scalar(scalar(spend)) else "-"
        lines.append(("wallet", *keys, *(address(network, 1, *own) for network in PUBLIC_NETWORKS), seed))
    several = wallets[0], wallets[5]   # one without a seed and one with
    for spend, view in several:
        keys = scalar(spend).hex(), scalar(view).hex()
        for account, index in ((0, 1), (0, 2), (1, 0), (1, 1), (2, 0), (49, 199), (2**31 - 1, 2**31 - 1)):
            lines.append(("subaddress", *keys, str(account), str(index),
                          *(subaddress(network, spend, view, account, index) for network in PUBLIC_NETWORKS)))
        own = public_key(spend), public_key(view)
        for payment_id in ("0123456789abcdef", "0000000000000000", "ffffffffffffffff"):
            lines.append(("integrated", *keys, payment_id, *(
                address(network, 2, *own, bytes.fromhex(payment_id)) for network in PUBLIC_NETWORKS)))
    lines += address_vectors(*several[0]) + seed_vectors(several[1][0]) + amount_vectors() + link_vectors(*several[0])
    for line in lines:
        if any("\t" in field or "\n" in field for field in line) or not line[-1].strip():
            sys.exit(f"reference.py is wrong: this does not fit into a line: {line}")
    return ["\t".join(line) for line in lines]

# ------------------------------------------------------------------ The checks
def check_self() -> int:
    """Values that everybody can look up, so that all implementations cannot share one mistake."""
    spend, problem = read_seed(MONERO_SEED)
    if problem:
        sys.exit(f"reference.py is wrong: it refuses the seed of Monero's tests: {problem}")
    view = hash_to_scalar(scalar(spend))
    NETWORKS["monero"] = ("mainnet", 18, 19, 42, 18080, 18081, 10000)
    monero = [subaddress("monero", spend, view, *numbers) for numbers in ((0, 0), (0, 1), (1, 0), (1, 1), (2, 0))]
    del NETWORKS["monero"]
    known = [
        (keccak256(b"").hex(), "c5d2460186f7233c927e7db2dcc703c0e500b653ca82273b7bfad8045d85a470"),
        (keccak256(b"abc").hex(), "4e03657aea45a94fc7d47ba826c8d667c0d1e6e33a64a036ec44f58fa12d6c45"),
        (encode(BASE).hex(), "58" + "66" * 31),
        # RFC 8032, section 7.1, test 1: the scalar is the clamped first half of SHA-512 of the seed
        (public_key(0x4FE94D9006F020A5A3C080D96827FFFD3C010AC0F12E7A42CB33284F86837C30).hex(),
         "d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a"),
        (hashlib.sha256("\n".join(WORDS).encode()).hexdigest(), WORDS_SHA256),
        # Block 0 of Monero (tests/unit_tests and src/checkpoints in its source)
        (genesis_hash("013c01ff0001ffffffffffff03029b2e4c0281c0b02e7c53291a94d1d0cbff8883f8024f5142ee494ffbbd0880712101"
                      "7767aafcde9be00dcfd098715ebcf7f410daebc582fda69d24a28e9d0bc890d1", 10000),
         "418015bb9ae982a1975da7d79277c2705727a56894ba0fb246adaabb1f4632e3"),
        (seed_of(scalar(spend)), MONERO_SEED),
        (scalar(spend).hex(), MONERO_KEYS[0]), (scalar(view).hex(), MONERO_KEYS[1]),
        *zip(monero, MONERO_ADDRESSES)]
    for spend_key, view_key, expected in OMBRE_WALLETS:
        keys = [int.from_bytes(bytes.fromhex(key), "little") for key in (spend_key, view_key)]
        known.append((address("mainnet", 1, *map(public_key, keys)), expected))
    for got, expected in known:
        if got != expected:
            sys.exit(f"reference.py is wrong: got {got}, expected {expected}")
    if multiply(L, BASE) != NEUTRAL or len({encode(point) for point in small_order_points()}) != 8:
        sys.exit("reference.py is wrong: the group orders do not fit")
    return len(known) + 2

def check_vectors() -> int:
    if not VECTORS.is_file():
        sys.exit("tests/vectors.txt is missing; --write makes it")
    lines, expected = VECTORS.read_text().splitlines(), (HEADER + "\n".join(vector_lines())).splitlines()
    for number, (line, right) in enumerate(zip(lines, expected), 1):
        if line != right:
            sys.exit(f"tests/vectors.txt, line {number}, is not what this script computes:\n  {line}\n  {right}")
    if len(lines) != len(expected):
        sys.exit(f"tests/vectors.txt has {len(lines)} lines instead of {len(expected)}")
    return sum(not line.startswith("#") for line in lines)

if __name__ == "__main__":
    if sys.argv[1:] == ["--write"]:
        check_self()
        VECTORS.write_text(HEADER + "".join(line + "\n" for line in vector_lines()))
        print(f"wrote {VECTORS.relative_to(ROOT)}")
    elif sys.argv[1:]:
        sys.exit("usage: python3.15 tests/reference.py [--write]")
    else:
        counts = {"known values": check_self(), "vectors": check_vectors()}
        print(", ".join(f"{count} {name}" for name, count in counts.items()))
        print(f"PASS {sum(counts.values())} checks")
