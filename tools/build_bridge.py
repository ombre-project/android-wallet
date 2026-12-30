#!/usr/bin/env python3.15
# /// script
# requires-python = ">=3.15"
# dependencies = []
# ///
# SPDX-License-Identifier: BSD-3-Clause
#
# Builds the bridge to Ombre's wallet library, bridge/src/main/cpp, for this computer, so that the tests can use it:
# build/bridge/libombre.so. A phone needs another one, which the NDK builds (planned).
#
# The wallet library and all that it needs come from an Ombre source folder that is built in build/release, the target
# wallet_api included. This script compiles one small file with the compiler of that build, and links it. That takes a
# few seconds and 200 MB of memory. It changes nothing in Ombre's folder.
#
# tests/run-tests.py runs it. By itself, from the repository folder:
#   python3.15 tools/build_bridge.py [--ombre FOLDER] [--tools FOLDER]
import sys

if sys.version_info < (3, 15):
    sys.exit(f"build_bridge.py needs Python 3.15 or newer; this is Python {sys.version.split()[0]}.")
import argparse, re, shlex, subprocess
from pathlib import Path

sys.dont_write_bytecode = True
import get_tools

ROOT = Path(__file__).resolve().parent.parent
SOURCE = ROOT / "bridge/src/main/cpp"
TARGET = ROOT / "build/bridge/libombre.so"

def linked(build: Path) -> tuple[Path, list[str]]:
    """The words with which Ombre's build links its program wallet-rpc, and the folder where it does that. The bridge
    needs the same libraries."""
    for file in (build / "src/wallet/CMakeFiles").glob("*/link.txt"):   # a build with make
        words = shlex.split(file.read_text())
        if "-o" in words and words[words.index("-o") + 1].endswith("wallet-rpc"):
            return build / "src/wallet", words
    if (ninja := build / "build.ninja").is_file():
        text = ninja.read_text()
        if found := re.search(r"^build bin/\S*wallet-rpc: .*\n(?:  .*\n)*?  LINK_LIBRARIES = (.*)$", text, re.M):
            return build, shlex.split(found[1])
    sys.exit(f"{build} does not say how it links wallet-rpc, neither for make nor for Ninja")

def libraries(build: Path) -> list[str]:
    folder, words = linked(build)
    found: list[str] = []
    for word in words:
        if re.search(r"\.(a|so)(\.[0-9]+)*$", word):
            path = folder / word
            # The system's static libraries are often made for programs only, and do not fit into a shared one.
            if path.suffix == ".a" and not path.resolve().is_relative_to(build.resolve()):
                path = shared if (shared := path.with_suffix(".so")).exists() else path
            word = str(path)
        elif not word.startswith(("-l", "-L")):
            continue
        if word not in found:
            found.append(word)
    return found

def main() -> None:
    parser = argparse.ArgumentParser(description="Builds the bridge to Ombre's wallet library for this computer.")
    parser.add_argument("--ombre", default="~/ombre", metavar="FOLDER",
                        help="Ombre's source folder, built in build/release (default: ~/ombre)")
    parser.add_argument("--tools", default=get_tools.DEFAULT, metavar="FOLDER",
                        help=f"where tools/get_tools.py put the JDK (default: {get_tools.DEFAULT})")
    options = parser.parse_args()
    ombre = Path(options.ombre).expanduser().resolve()
    build = ombre / "build/release"
    if not (library := build / "lib/libwallet_api.a").is_file():
        sys.exit(f"{library} not found; build it with: cmake --build {build} --target wallet_api")
    jni = get_tools.Toolchain(options.tools).path("jdk") / "include"
    if not (jni / "jni.h").is_file():
        sys.exit(f"{jni}/jni.h not found; run python3.15 tools/get_tools.py first")
    compiler = re.search(r"^CMAKE_CXX_COMPILER:\w+=(.+)$", (build / "CMakeCache.txt").read_text(), re.M)[1]
    TARGET.parent.mkdir(parents=True, exist_ok=True)
    # noexecstack: a part of Ombre in assembly language does not say that it can do without code on the stack. Then the
    # linker asks for that, and newer systems refuse to load the library.
    command = [
        compiler, "-std=c++17", "-O2", "-fPIC", "-fvisibility=hidden", "-fstack-protector-strong", "-Wall", "-Wextra",
        "-Wpedantic", "-Wshadow", "-Wconversion", "-I", jni, "-I", jni / "linux", "-isystem", ombre / "src/wallet/api",
        SOURCE / "bridge.cpp", "-shared", "-o", TARGET, f"-Wl,--version-script={SOURCE / 'exports.txt'}",
        "-Wl,--no-undefined", "-Wl,--gc-sections", "-Wl,--as-needed", "-Wl,-z,relro,-z,now,-z,noexecstack",
        "-Wl,--start-group", library, *libraries(build), "-Wl,--end-group"]
    if (code := subprocess.run([str(word) for word in command], cwd=ROOT).returncode) != 0:
        sys.exit(f"{compiler} ended with exit code {code}")
    print(f"{TARGET.relative_to(ROOT)}: {TARGET.stat().st_size / 1e6:.1f} MB")

if __name__ == "__main__":
    main()
