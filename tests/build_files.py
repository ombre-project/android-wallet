#!/usr/bin/env python3.15
# /// script
# requires-python = ">=3.15"
# dependencies = []
# ///
# SPDX-License-Identifier: BSD-3-Clause
#
# Checks what no compiler checks: that the files of the build name the same versions, that every download has a
# checksum, and that the app keeps its promises on privacy in its manifest, its rules and its source. It reads files and
# needs neither the network nor the Android SDK. tests/apk_check.py looks at the finished app.
#
# Run from the repository folder:
#   python3.15 tests/build_files.py
import sys

if sys.version_info < (3, 15):
    sys.exit(f"build_files.py needs Python 3.15 or newer; this is Python {sys.version.split()[0]}.")
import re, tomllib
import xml.etree.ElementTree as ElementTree
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
ANDROID = "{http://schemas.android.com/apk/res/android}"
MANIFEST = "app/src/main/AndroidManifest.xml"
PERMISSIONS = {"INTERNET", "ACCESS_LOCAL_NETWORK", "USE_BIOMETRIC"}
# Google's services that are not open source, and services that watch users. No library may bring one of them.
UNWANTED = ("com.google.android.gms", "com.google.firebase", "com.google.mlkit", "com.google.android.play",
            "com.crashlytics", "com.android.installreferrer", "io.sentry", "com.bugsnag", "com.facebook", "com.appsflyer")
# Everything that could write a secret into a log or give it to other apps.
FORBIDDEN = (r"\bLog\.", r"\bprintln\(", r"\bprint\(", r"printStackTrace", r"System\.(out|err)", r"\bTimber\b",
             r"java\.util\.logging", r"\bClipboard", r"LocalClipboard", r"\bWebView\b",
             r"\b(cout|cerr|clog)\b", r"printf|\bf?puts\b", r"__android_log", r"\bsyslog\b", r"StringUTF|StringChars")

checks = 0

def check(ok: bool, what: str) -> None:
    global checks
    if not ok:
        raise RuntimeError(what)
    checks += 1

def same(got: object, expected: object, what: str) -> None:
    check(got == expected, f"{what}\n  got      {got!r}\n  expected {expected!r}")

def read(name: str) -> str:
    return (ROOT / name).read_text()

def xml(name: str) -> ElementTree.Element:
    return ElementTree.parse(ROOT / name).getroot()

def check_versions() -> None:
    """tools/toolchain.toml and the files of Gradle have some versions twice."""
    tools, catalog = tomllib.loads(read("tools/toolchain.toml")), tomllib.loads(read("gradle/libs.versions.toml"))
    versions = catalog["versions"]
    for tool, name in (("kotlin", "kotlin"), ("junit", "junit"), ("serialization-core", "serialization"),
                       ("serialization-json", "serialization"), ("android-build-tools", "buildTools")):
        same(tools[tool]["version"], versions[name], f"version of {tool}")
    same(tools["android-platform"]["version"], f"{versions['compileSdk']}.{versions['compileSdkMinor']}", "Android SDK")
    for entry in catalog["plugins"].values():
        if entry["id"].startswith("org.jetbrains.kotlin."):
            same(entry["version"], {"ref": "kotlin"}, entry["id"])
    for name, version in versions.items():
        check(re.fullmatch(r"\d[\w.-]*", version) is not None and "+" not in version, f"{name} = {version} is not exact")
    wrapper = dict(line.split("=", 1) for line in read("gradle/wrapper/gradle-wrapper.properties").splitlines()
                   if "=" in line and not line.startswith("#"))
    same(wrapper["distributionUrl"].replace("\\", ""), tools["gradle"]["url"], "Gradle's address")
    same(wrapper["distributionSha256Sum"], tools["gradle"]["sha256"], "Gradle's checksum")

def check_downloads() -> None:
    """gradle/verification-metadata.xml: Gradle refuses every library that is not in it."""
    root = xml("gradle/verification-metadata.xml")
    space = root.tag.partition("}")[0] + "}"
    same(root.findtext(f"{space}configuration/{space}verify-metadata"), "true", "verify-metadata")
    check(root.find(f"{space}configuration/{space}trusted-artifacts") is None, "some artifacts are not verified")
    sums: dict[str, str] = {}
    for component in root.iter(f"{space}component"):
        group = component.get("group")
        check(not group.startswith(UNWANTED), f"{group} is a library of the watching kind")
        for artifact in component.iter(f"{space}artifact"):
            values = [entry.get("value") for entry in artifact.iter(f"{space}sha256")]
            check(len(values) == 1 and re.fullmatch("[0-9a-f]{64}", values[0]) is not None,
                  f"{artifact.get('name')} has no checksum")
            sums[artifact.get("name")] = values[0]
    for name, tool in tomllib.loads(read("tools/toolchain.toml")).items():
        if tool["url"].endswith(".jar"):   # the same files, downloaded by two programs
            file = tool["url"].rpartition("/")[2]
            same(sums.get(file), tool["sha256"], f"checksum of {file}")

def check_promises() -> None:
    manifest = xml(MANIFEST)
    same({entry.get(f"{ANDROID}name") for entry in manifest.iter("uses-permission")},
         {f"android.permission.{name}" for name in PERMISSIONS}, "permissions")
    application = manifest.find("application")
    for name, value in (("allowBackup", "false"), ("dataExtractionRules", "@xml/data_extraction_rules"),
                        ("fullBackupContent", "@xml/backup_rules"),
                        ("networkSecurityConfig", "@xml/network_security_config")):
        same(application.get(ANDROID + name), value, f"android:{name}")
    check(application.get(f"{ANDROID}usesCleartextTraffic") is None, "network_security_config.xml decides about HTTP")

    network = xml("app/src/main/res/xml/network_security_config.xml")
    rules = [entry.get("cleartextTrafficPermitted") for entry in network if entry.tag in ("base-config", "domain-config")]
    same((network[0].tag, set(rules)), ("base-config", {"false"}), "plain HTTP")
    same({entry.get("src") for entry in network.iter("certificates")}, {"system"}, "whose certificates count")

    everything = {f"{storage}{name}" for storage in ("", "device_") for name in ("root", "file", "database", "sharedpref")}
    everything.add("external")
    rules = xml("app/src/main/res/xml/data_extraction_rules.xml")
    same([part.tag for part in rules], ["cloud-backup", "device-transfer"], "parts of the rules for backups")
    for part in (*rules, xml("app/src/main/res/xml/backup_rules.xml")):
        same([(entry.tag, entry.get("path")) for entry in part], [("exclude", ".")] * len(everything), part.tag)
        same({entry.get("domain") for entry in part}, everything, f"what {part.tag} leaves out")

    build = read("app/build.gradle.kts")
    for line in ('applicationId = "cash.ombre.wallet"', "includeInApk = false", "includeInBundle = false"):
        check(line in build, f"app/build.gradle.kts has no {line}")
    addresses = set(re.findall(r"^\s*(\w+)(?: \{|\(\))$", read("settings.gradle.kts"), re.M)) & {
        "google", "mavenCentral", "mavenLocal", "gradlePluginPortal", "maven", "jcenter"}
    same(addresses, {"google", "mavenCentral"}, "where libraries come from")

def check_source() -> None:
    files = [file for folder in ("app", "bridge", "core", "logic")
             for file in (ROOT / folder / "src/main").rglob("*.*") if file.suffix in (".kt", ".cpp")]
    check(len(files) > 25, f"only {len(files)} source files")
    for file in files:
        text = re.sub(r"/\*.*?\*/", "", file.read_text(), flags=re.S)
        text = re.sub(r"(?<!:)//.*", "", text)   # comments may name what the code must not use
        for pattern in FORBIDDEN:
            check(re.search(pattern, text) is None, f"{file.relative_to(ROOT)} has {pattern}")
    # The copy of this repository on GitHub can move. No file that users get may lead there.
    for file in (*files, *(ROOT / "app/src/main/res").rglob("*.xml"), ROOT / "README.md", ROOT / MANIFEST):
        check("github.com/ombre" not in file.read_text().lower(), f"{file.relative_to(ROOT)} leads to GitHub")

def check_bridge() -> None:
    """Both sides of the bridge call its functions by their place in a list. Both lists have to be the same."""
    kotlin = read("bridge/src/main/kotlin/cash/ombre/wallet/bridge/Native.kt")
    names = re.findall(r"\b[A-Z_]{3,}\b", re.search(r"enum class Function \{(.*?)\}", kotlin, re.S)[1])
    table = re.search(r"const Function FUNCTIONS\[\] = \{(.*?)\n\};", read("bridge/src/main/cpp/bridge.cpp"), re.S)[1]
    entries = re.findall(r'\{"(\w+)", (true|false), (\w+)\},', table)
    same([name for name, _, _ in entries], names, "functions of the bridge")
    check(len(names) > 40 and len(set(names)) == len(names), f"{len(names)} functions")
    for name, _, function in entries:   # such as SET_NOTE and setNote
        same(function, re.sub(r"_(\w)", lambda found: found[1].upper(), name.lower()), f"what {name} calls")
    first = next(name for name, needs_wallet, _ in entries if needs_wallet == "true")
    same([needs == "true" for _, needs, _ in entries], [number >= names.index(first) for number in range(len(names))],
         "first the functions that need no wallet")

if __name__ == "__main__":
    try:
        check_versions()
        check_downloads()
        check_promises()
        check_source()
        check_bridge()
    except RuntimeError as error:
        sys.exit(f"FAIL {error}")
    print(f"PASS {checks} checks")
