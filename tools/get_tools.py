#!/usr/bin/env python3.15
# /// script
# requires-python = ">=3.15"
# dependencies = []
# ///
# SPDX-License-Identifier: BSD-3-Clause
#
# Downloads the tools of tools/toolchain.toml, once: about 235 MB, and 400 MB when unpacked. Everything goes into one
# folder, ~/.cache/ombre-android-wallet. Nothing else on the computer changes, and deleting that folder removes it all.
# A file whose SHA-256 checksum is not the one in toolchain.toml is deleted before anything reads it.
#
# That is enough for tests/run-tests.py. With --app, it also gets what tools/build_app.py needs: Gradle, and two
# packages of Google's Android SDK. That is 270 MB more, and 500 MB when unpacked. Gradle itself downloads the libraries
# of the app later, another 700 MB.
#
# A download that breaks off goes on where it stopped when the script runs again.
#
# Run from the repository folder:
#   python3.15 tools/get_tools.py [--app] [--tools FOLDER]
import sys

if sys.version_info < (3, 15):
    sys.exit(f"get_tools.py needs Python 3.15 or newer; this is Python {sys.version.split()[0]}.")
import argparse, hashlib, http.client, os, platform, shutil, ssl, tarfile, time, tomllib, urllib.request, zipfile
from pathlib import Path

DEFAULT = Path("~/.cache/ombre-android-wallet")
TOOLS = tomllib.loads((Path(__file__).resolve().parent / "toolchain.toml").read_text())
SYSTEM_CERTIFICATES = "/etc/ssl/certs/ca-certificates.crt"
NETWORK_ERRORS = (OSError, http.client.HTTPException)
PAUSES = (3, 10, 30)   # seconds between the attempts

def names(for_app: bool) -> list[str]:
    """The tools for the tests, or for building the app as well."""
    return [name for name, tool in TOOLS.items() if for_app or not tool.get("only-for-app")]

def label(name: str) -> str:
    """The tool with its version, such as jdk-25.0.5.1+2 or junit-4.13.2.jar."""
    tool = TOOLS[name]
    return f"{name}-{tool['version']}{'.jar' if tool['url'].endswith('.jar') else ''}"

class Toolchain:
    """Where the tools are, or will be."""

    def __init__(self, folder: str | Path = DEFAULT) -> None:
        self.folder = Path(folder).expanduser().resolve()

    def path(self, name: str) -> Path:
        """The folder of an unpacked archive, or the jar itself."""
        return self.folder / TOOLS[name].get("path", label(name))

    def mark(self, name: str) -> Path:
        """A file that is there once the tool is complete. It has the checksum in its name."""
        return self.folder / f"{label(name)}.{TOOLS[name]['sha256'][:16]}.ok"

    def missing(self, for_app: bool = False) -> list[str]:
        return [name for name in names(for_app) if not (self.mark(name).is_file() and self.path(name).exists())]

    @property
    def java(self) -> Path:
        return self.path("jdk") / "bin/java"

    def kotlin(self, *names: str) -> list[Path]:
        return [self.path("kotlin") / f"lib/{name}.jar" for name in names]

def sha256(path: Path) -> str:
    with open(path, "rb") as file:
        return hashlib.file_digest(file, "sha256").hexdigest()

def fetch(url: str, part: Path, size: int) -> None:
    """Downloads what is missing at the end of `part`."""
    context = ssl.create_default_context()
    if Path(SYSTEM_CERTIFICATES).is_file():   # a Python that does not come from Debian may not find them by itself
        context.load_verify_locations(SYSTEM_CERTIFICATES)
    done = part.stat().st_size if part.is_file() else 0
    if done >= size:
        return
    request = urllib.request.Request(url, headers={"User-Agent": "ombre-android-wallet/get_tools.py"})
    if done:
        request.add_header("Range", f"bytes={done}-")
    with urllib.request.urlopen(request, timeout=60, context=context) as answer:
        with open(part, "ab" if answer.status == 206 else "wb") as file:   # 206: only the rest, as asked
            shutil.copyfileobj(answer, file, 2**20)

def download(name: str, target: Path) -> None:
    """Puts the tool's file at `target`, or ends the script."""
    tool, part = TOOLS[name], target.with_name(target.name + ".part")
    for pause in (*PAUSES, None):   # Maven Central, for one, sends busy networks away for a moment
        try:
            fetch(tool["url"], part, tool["size"])
            break
        except NETWORK_ERRORS as error:
            if pause is None:
                raise
            print(f"{label(name)}: {error}; trying again in {pause} seconds", flush=True)
            time.sleep(pause)
    if part.stat().st_size != tool["size"] or (found := sha256(part)) != tool["sha256"]:
        size = part.stat().st_size
        if size < tool["size"]:
            sys.exit(f"{name}: the download broke off after {size} of {tool['size']} bytes; run this again")
        part.unlink()
        sys.exit(f"{name}: the downloaded file is not the expected one ({size} bytes); it was deleted\n"
                 f"  {tool['url']}")
    part.rename(target)

def unpack(name: str, archive: Path, target: Path) -> None:
    """Unpacks an archive that has everything in one folder. That folder becomes `target`."""
    unfinished = target.with_name(target.name + ".unpacking")
    for old in (unfinished, target):
        shutil.rmtree(old, ignore_errors=True)
    if archive.name.endswith(".zip"):
        with zipfile.ZipFile(archive) as file:
            file.extractall(unfinished)
            for entry in file.infolist():   # extractall() does not say which files are programs
                if entry.external_attr >> 16 & 0o100 and not entry.is_dir():
                    (unfinished / entry.filename).chmod(0o755)
    else:
        with tarfile.open(archive) as file:
            file.extractall(unfinished, filter="data")   # refuses paths and links that lead out of the folder
    (folder,) = unfinished.iterdir()
    if text := TOOLS[name].get("package-xml"):
        (folder / "package.xml").write_text(text.lstrip())
    folder.rename(target)
    unfinished.rmdir()

def main() -> None:
    parser = argparse.ArgumentParser(description="Downloads the tools that build and test Ombre Android Wallet.")
    parser.add_argument("--app", action="store_true", help="also get what builds the app (270 MB more)")
    parser.add_argument("--tools", default=DEFAULT, metavar="FOLDER", help=f"where to put them (default: {DEFAULT})")
    options = parser.parse_args()
    toolchain, wanted = Toolchain(options.tools), names(options.app)
    if (system := (platform.system(), platform.machine())) != ("Linux", "x86_64"):
        sys.exit(f"tools/toolchain.toml has the tools for Linux on x86_64 only; this is {' on '.join(system)}")
    missing = toolchain.missing(options.app)
    for name in wanted:
        tool, target = TOOLS[name], toolchain.path(name)
        if name not in missing:
            print(f"{label(name)}: already there", flush=True)
            continue
        target.parent.mkdir(parents=True, exist_ok=True)
        print(f"{label(name)}: downloading {tool['size'] / 1e6:.1f} MB", flush=True)
        file = toolchain.folder / os.path.basename(tool["url"])
        download(name, file)
        if target.suffix == ".jar":
            if file != target:
                file.replace(target)
        else:
            unpack(name, file, target)
            file.unlink()
        toolchain.mark(name).touch()
        print(f"{label(name)}: checksum fits, ready", flush=True)
    print(f"All {len(wanted)} tools are in {toolchain.folder}")

if __name__ == "__main__":
    try:
        main()
    except NETWORK_ERRORS as error:
        sys.exit(f"stopped: {error}\nRun this again; a download goes on where it stopped.")
    except KeyboardInterrupt:
        sys.exit(130)
