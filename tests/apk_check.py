#!/usr/bin/env python3.15
# /// script
# requires-python = ">=3.15"
# dependencies = []
# ///
# SPDX-License-Identifier: BSD-3-Clause
#
# Looks into finished APKs, because libraries can bring permissions, services and files that nobody asked for:
#   - the permissions, what other apps can start, backups, and whether it can be debugged;
#   - no code of Google Play Services, Firebase and their like, no list of libraries that only Google can read, and no
#     link to the copy of this repository on GitHub;
#   - native code that also works with memory pages of 16 KB.
#
# Run from the repository folder, after tools/build_app.py:
#   python3.15 tests/apk_check.py [--tools FOLDER] [APK ...]
# Without a name, it takes the debug and the release APK of the last build.
import sys

if sys.version_info < (3, 15):
    sys.exit(f"apk_check.py needs Python 3.15 or newer; this is Python {sys.version.split()[0]}.")
import argparse, re, struct, subprocess, tomllib, zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
sys.dont_write_bytecode = True
sys.path[:0] = [str(ROOT / "tools"), str(ROOT / "tests")]
import build_files, get_tools

OUTPUTS = ROOT / "app/build/outputs/apk"
PAGE = 2**14
GOOGLE_BLOCK = 0x504B4453   # the encrypted list of libraries in the signing block

checks = 0

def check(ok: bool, what: str) -> None:
    global checks
    if not ok:
        raise RuntimeError(what)
    checks += 1

def same(got: object, expected: object, what: str) -> None:
    check(got == expected, f"{what}\n  got      {got!r}\n  expected {expected!r}")

class Element:
    """One element of the manifest, as `aapt2 dump xmltree` prints it."""

    def __init__(self, name: str, depth: int) -> None:
        self.name, self.depth, self.attributes, self.children = name, depth, {}, []

    def all(self, name: str) -> list["Element"]:
        return [child for child in self.children if child.name == name]

    def __getitem__(self, name: str) -> str | None:
        return self.attributes.get(name)

def read_manifest(aapt2: Path, apk: Path) -> Element:
    text = subprocess.run([aapt2, "dump", "xmltree", "--file", "AndroidManifest.xml", apk], capture_output=True, text=True,
                          check=True).stdout
    path = [Element("", -1)]
    for line in text.splitlines():
        depth = len(line) - len(line.lstrip())
        if found := re.match(r"\s*E: ([\w.-]+)", line):
            element = Element(found[1], depth)
            while path[-1].depth >= depth:
                path.pop()
            path[-1].children.append(element)
            path.append(element)
        elif found := re.match(r'\s*A: (?:http\S*:)?([\w-]+)(?:\(0x\w+\))?=(?:"(.*?)"|(\S+))(?: \(Raw:.*)?$', line):
            path[-1].attributes[found[1]] = found[2] if found[2] is not None else found[3]
    return path[0].all("manifest")[0]

def check_manifest(manifest: Element, is_debug: bool) -> str:
    catalog = tomllib.loads((ROOT / "gradle/libs.versions.toml").read_text())["versions"]
    package = "cash.ombre.wallet" + (".debug" if is_debug else "")
    same(manifest["package"], package, "package")
    sdk = manifest.all("uses-sdk")[0]
    same((sdk["minSdkVersion"], sdk["targetSdkVersion"]), (catalog["minSdk"], catalog["targetSdk"]), "Android versions")
    own = f"{package}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION"   # keeps other apps out; androidx.core brings it
    same({entry["name"] for entry in manifest.all("uses-permission")},
         {f"android.permission.{name}" for name in build_files.PERMISSIONS} | {own}, "permissions")
    same([(entry["name"], entry["protectionLevel"]) for entry in manifest.all("permission")], [(own, "0x00000002")],
         "permissions of its own")
    application = manifest.all("application")[0]
    same(application["allowBackup"], "false", "allowBackup")
    for name in ("dataExtractionRules", "fullBackupContent", "networkSecurityConfig"):
        check(application[name] is not None, f"no {name}")
    same(application["usesCleartextTraffic"], None, "usesCleartextTraffic")
    same(application["debuggable"], "true" if is_debug else None, "debuggable")
    same(application["testOnly"], None, "testOnly")
    parts = [part for kind in ("activity", "activity-alias", "service", "receiver", "provider")
             for part in application.all(kind)]
    # The receiver belongs to Jetpack. It takes orders only from the system and from a developer's computer.
    same({part["name"]: part["permission"] for part in parts if part["exported"] == "true"},
         {"cash.ombre.wallet.MainActivity": None,
          "androidx.profileinstaller.ProfileInstallReceiver": "android.permission.DUMP"}, "open to other apps")
    started = [data["name"] for part in parts for data in part.all("meta-data")]
    check("androidx.emoji2.text.EmojiCompatInitializer" not in started, "it would load emoji through Google Play Services")
    return f"{package} {manifest['versionName']} ({manifest['versionCode']})"

def check_content(apk: Path) -> None:
    unwanted = [b"L" + name.replace(".", "/").encode() + b"/" for name in build_files.UNWANTED]
    with zipfile.ZipFile(apk) as archive, open(apk, "rb") as file:
        names = archive.namelist()
        check(len(names) == len(set(names)), "two files have the same name")
        for name in names:
            data = archive.read(name)
            if name.endswith(".dex"):
                for library in unwanted:
                    check(library not in data, f"{name} has code of {library.decode()}")
            check(b"github.com/ombre" not in data.lower(), f"{name} leads to GitHub")
            if name.endswith(".so"):
                check_library(archive.getinfo(name), data, file)
        check(not any("version-control-info" in name for name in names), "it depends on the state of the repository")
    check(GOOGLE_BLOCK not in signing_blocks(apk.read_bytes()), "it has a list of libraries that only Google can read")

def check_library(entry: zipfile.ZipInfo, data: bytes, apk) -> None:
    """Android maps native code right out of the APK. For pages of 16 KB, everything has to lie on such a border."""
    if data[4] != 2:   # 32 bits: phones with such pages do not run it
        return
    table, = struct.unpack_from("<Q", data, 32)
    size, count = struct.unpack_from("<HH", data, 54)
    aligns = [struct.unpack_from("<Q", data, table + i * size + 48)[0] for i in range(count)
              if struct.unpack_from("<I", data, table + i * size)[0] == 1]   # PT_LOAD
    check(aligns != [] and min(aligns) >= PAGE, f"{entry.filename}: aligned to {aligns}")
    apk.seek(entry.header_offset + 26)
    begin = entry.header_offset + 30 + sum(struct.unpack("<HH", apk.read(4)))
    check(entry.compress_type == zipfile.ZIP_STORED and begin % PAGE == 0, f"{entry.filename}: not on a border of 16 KB")

def signing_blocks(data: bytes) -> list[int]:
    """The numbers of the parts of an APK's signing block, which stands between its files and their list."""
    end = data.rindex(b"PK\5\6")
    start, = struct.unpack_from("<I", data, end + 16)
    if data[start - 16:start] != b"APK Sig Block 42":
        return []
    size, = struct.unpack_from("<Q", data, start - 24)
    position, numbers = start - size, []
    while position < start - 24:
        length, number = struct.unpack_from("<QI", data, position)
        numbers.append(number)
        position += 8 + length
    return numbers

def main() -> None:
    parser = argparse.ArgumentParser(description="Looks into finished APKs of Ombre Android Wallet.")
    parser.add_argument("apk", nargs="*", type=Path, help="default: the debug and the release APK of the last build")
    parser.add_argument("--tools", default=get_tools.DEFAULT, metavar="FOLDER",
                        help=f"where tools/get_tools.py put the tools (default: {get_tools.DEFAULT})")
    options = parser.parse_args()
    aapt2 = get_tools.Toolchain(options.tools).path("android-build-tools") / "aapt2"
    if not aapt2.is_file():
        sys.exit(f"{aapt2} not found; run python3.15 tools/get_tools.py --app first")
    for apk in options.apk or [OUTPUTS / "debug/app-debug.apk", OUTPUTS / "release/app-release-unsigned.apk"]:
        manifest = read_manifest(aapt2, apk)
        what = check_manifest(manifest, is_debug=manifest["package"].endswith(".debug"))
        check_content(apk)
        print(f"{apk.name}: {what}, {apk.stat().st_size / 1e6:.1f} MB", flush=True)

if __name__ == "__main__":
    try:
        main()
    except RuntimeError as error:
        sys.exit(f"FAIL {error}")
    print(f"PASS {checks} checks")
