#!/usr/bin/env python3.15
# /// script
# requires-python = ">=3.15"
# dependencies = []
# ///
# SPDX-License-Identifier: BSD-3-Clause
#
# Builds the app with the tools of tools/toolchain.toml: it only tells Gradle where they are. Whoever has a JDK, the
# Android SDK and this version of Gradle can do without this script:
#     gradle :app:assembleRelease
#
# Run `python3.15 tools/get_tools.py --app` once before. Everything that Gradle keeps goes into the same folder as the
# tools. It needs the network the first time, and about 4 GB of memory.
#
# Run from the repository folder:
#   python3.15 tools/build_app.py [--tools FOLDER] [what Gradle has to do]
# Without that, it does everything: the tests, the search for mistakes (Android lint), and both APKs. They are in
# app/build/outputs/apk.
import sys

if sys.version_info < (3, 15):
    sys.exit(f"build_app.py needs Python 3.15 or newer; this is Python {sys.version.split()[0]}.")
import argparse, os, subprocess
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
sys.dont_write_bytecode = True
import get_tools

EVERYTHING = (":core:test", ":logic:test", ":bridge:test", ":app:testDebugUnitTest", ":app:lintDebug",
              ":app:lintRelease", ":app:assembleDebug", ":app:assembleRelease")

def main() -> int:
    parser = argparse.ArgumentParser(description="Builds the app with the tools of tools/toolchain.toml.")
    parser.add_argument("--tools", default=get_tools.DEFAULT, metavar="FOLDER",
                        help=f"where tools/get_tools.py put the tools (default: {get_tools.DEFAULT})")
    options, tasks = parser.parse_known_args()
    toolchain = get_tools.Toolchain(options.tools)
    if missing := toolchain.missing(for_app=True):
        sys.exit(f"{', '.join(missing)} not found in {toolchain.folder}; run python3.15 tools/get_tools.py --app first")
    # Other programs may have set these for an Android SDK of their own.
    environment = {name: value for name, value in os.environ.items() if not name.startswith(("ANDROID_", "GRADLE_"))}
    environment |= {"JAVA_HOME": str(toolchain.path("jdk")), "ANDROID_HOME": str(toolchain.folder / "android-sdk"),
                    "GRADLE_USER_HOME": str(toolchain.folder / "gradle-home")}
    command = [toolchain.path("gradle") / "bin/gradle", "--no-daemon", "--console=plain", *(tasks or EVERYTHING)]
    return subprocess.run(command, cwd=ROOT, env=environment).returncode

if __name__ == "__main__":
    try:
        sys.exit(main())
    except KeyboardInterrupt:
        sys.exit(130)
