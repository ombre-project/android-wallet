#!/usr/bin/env python3.15
# /// script
# requires-python = ">=3.15"
# dependencies = []
# ///
# SPDX-License-Identifier: BSD-3-Clause
#
# Builds the parts of Ombre Android Wallet that do without Android, core/, logic/ and bridge/, and runs every test, one
# after another. Before each one it prints a start line,
#     === HH:MM:SS <relative path> ===        (at most 100 characters)
# and after it one result line with the time and the peak memory of its largest process. The output of a test is shown
# only if the test fails. The last line gives the totals.
# Exit code: 0 when everything passed, 1 when anything did not, 130 after Ctrl+C.
#
# The tests need no network: run tools/get_tools.py once before. The Kotlin compiler takes about 400 MB of memory. The
# last check, tests/bridge_check.py, takes the most: about 650 MB for four programs at the same time. Everything that is
# written goes into build/. A step that runs longer than LIMIT is stopped, and no step leaves a process behind.
#
# The app itself, app/, needs Gradle and the Android SDK. tools/build_app.py builds and tests it, and GitHub Actions
# does that for every push.
#
# Run from the repository folder:
#   python3.15 tests/run-tests.py [--ombre FOLDER]    FOLDER is Ombre's source, built in build/release (~/ombre)
#   python3.15 tests/run-tests.py --no-wallet         leaves out all that needs Ombre's source, wallet, node or library
import sys

if sys.version_info < (3, 15):
    sys.exit(f"run-tests.py needs Python 3.15 or newer; this is Python {sys.version.split()[0]}.")
import argparse, os, re, shutil, signal, subprocess, threading, time
from dataclasses import dataclass
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
sys.dont_write_bytecode = True
sys.path.insert(0, str(ROOT / "tools"))
import get_tools

BUILD = ROOT / "build"
MAIN, TESTS = "src/main/kotlin", "src/test/kotlin"
LIMIT = 900      # seconds that one step may take
PATIENCE = 10    # seconds that a process gets to clean up when it is told to end
WIDTH = 100

def start_line(path: str) -> str:
    line = f"=== {time.strftime('%H:%M:%S')} {path} ==="
    return line if len(line) <= WIDTH else line[:WIDTH - 7] + "... ==="

@dataclass(slots=True)
class Result:
    output: str
    problem: str       # empty if the command ended well
    seconds: float
    megabytes: float   # the most that one of its processes had in memory

def run(command: list[object], environment: dict[str, str]) -> Result:
    """Runs a command in a process group of its own and ends that group, whatever happens."""
    begin = time.monotonic()
    process = subprocess.Popen([str(part) for part in command], cwd=ROOT, env=environment, stdin=subprocess.DEVNULL,
                               stdout=subprocess.PIPE, stderr=subprocess.STDOUT, start_new_session=True)
    problems: list[str] = []
    has_ended = threading.Event()

    def send(number: int) -> bool:
        """Sends a signal to the whole group; False if nothing is left of it. Signal 0 only asks."""
        try:
            os.killpg(process.pid, number)
            return True
        except ProcessLookupError:
            return False

    def stop() -> None:
        """Runs in the timer's thread. It leaves it to the main thread to collect the process."""
        problems.append(f"stopped after {LIMIT} seconds")
        send(signal.SIGTERM)
        if not has_ended.wait(PATIENCE):
            send(signal.SIGKILL)

    def end() -> None:
        """Ends what is left of the group, after a signal to this script, for example."""
        for number in (signal.SIGTERM, signal.SIGKILL):
            deadline = time.monotonic() + PATIENCE
            is_left = send(number)
            while is_left and time.monotonic() < deadline:
                process.poll()   # a process that has ended stays in the group until somebody collects it
                time.sleep(0.05)
                is_left = send(0)
            if not is_left:
                return

    timer = threading.Timer(LIMIT, stop)
    timer.start()
    try:
        output = process.stdout.read().decode(errors="replace")   # until every process of the group has closed it
        _, status, usage = os.wait4(process.pid, 0)
        process.returncode = os.waitstatus_to_exitcode(status)
        if process.returncode != 0 and not problems:
            problems.append(f"exit code {process.returncode}")
        if send(0):
            problems.append("it left a process running, which was stopped")
        return Result(output, ", ".join(problems), time.monotonic() - begin, usage.ru_maxrss / 1024)
    finally:
        timer.cancel()
        has_ended.set()
        end()
        process.stdout.close()

class Runner:
    def __init__(self, toolchain: get_tools.Toolchain) -> None:
        self.toolchain = toolchain
        self.passed = {"Kotlin tests": 0, "Python checks": 0}
        self.failed: list[str] = []
        self.megabytes = 0.0
        # Java and Kotlin read options from the environment and write into the home folder. Here they do neither.
        unwanted = {"JAVA_TOOL_OPTIONS", "_JAVA_OPTIONS", "JDK_JAVA_OPTIONS", "JAVA_OPTS", "CLASSPATH"}
        self.environment = {name: value for name, value in os.environ.items() if name not in unwanted}
        self.environment["PYTHONDONTWRITEBYTECODE"] = "1"

    def step(self, path: str, command: list[object], environment: dict[str, str], pattern: str = "",
             kind: str = "") -> bool:
        """One step. `pattern` finds the number of passed tests in the output. A step that has to run tests and does
        not say that it ran one has failed."""
        print(start_line(path), flush=True)
        result = run(command, environment)
        found = re.search(pattern, result.output) if pattern else None
        if pattern and not found and not result.problem:
            result.problem = "it does not say how many tests it passed"
        count = int(found[1]) if found and not result.problem else 0
        if pattern and not count and not result.problem:
            result.problem = "it ran no test"
        self.megabytes = max(self.megabytes, result.megabytes)
        tests = f"{count} {kind.split()[1]}, " if kind and not result.problem else ""
        print(f"    {'FAILED' if result.problem else 'ok'}, {tests}{result.seconds:.1f} s, {result.megabytes:.0f} MB",
              flush=True)
        if result.problem:
            self.failed.append(path)
            print(f"{result.output.rstrip()}\n{result.problem}", flush=True)
        elif kind:
            self.passed[kind] += count
        return not result.problem

    def java(self, classpath: list[Path], *arguments: object) -> list[object]:
        return [self.toolchain.java, "-Xmx512m", "-XX:+UseSerialGC", "-XX:TieredStopAtLevel=1", "-XX:-UsePerfData",
                f"-Djava.io.tmpdir={BUILD / 'tmp'}", "-Dstdout.encoding=UTF-8", "-Dstderr.encoding=UTF-8",
                "-cp", os.pathsep.join(map(str, classpath)), *arguments]

    def compile(self, sources: str, target: Path, libraries: list[Path], options: list[str]) -> bool:
        compiler = self.toolchain.kotlin("kotlin-compiler", "kotlin-stdlib", "kotlin-script-runtime", "kotlin-reflect",
                                         "kotlinx-coroutines-core-jvm", "annotations-13.0")
        command = self.java(
            compiler, "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler", "-no-stdlib", "-no-reflect", "-Werror", "-Wextra",
            "-progressive", *options, "-cp", os.pathsep.join(map(str, libraries)), "-d", target, sources)
        # Newer JDKs warn about what the compiler does inside. That is the compiler's business.
        command[1:1] = ["--enable-native-access=ALL-UNNAMED", "--sun-misc-unsafe-memory-access=allow"]
        return self.step(f"{sources} (build)", command, self.environment | {"HOME": str(BUILD / "home")})

    def kotlin(self, module: str, libraries: list[Path], options: list[str], *more: Path) -> list[Path] | None:
        """Builds a module and its tests, which can need `more` libraries, and runs each test class in a Java machine of
        its own. It returns where its classes are, those of the tests too, and what they need; None if they did not
        compile."""
        main, tests = BUILD / "classes" / module, BUILD / "classes" / f"{module}-test"
        libraries = [*self.toolchain.kotlin("kotlin-stdlib"), *libraries]
        for_tests = [main, *libraries, *more, *self.toolchain.kotlin("kotlin-test", "kotlin-test-junit"),
                     self.toolchain.path("junit"), self.toolchain.path("hamcrest")]
        # Android 9 has little more than the class library of Java 8. With that one, the compiler refuses what is newer.
        options = [*options, "-Xjdk-release=1.8"]
        friend = f"-Xfriend-paths={main}"   # so that the tests see what is internal
        if not (self.compile(f"{module}/{MAIN}", main, libraries,
                             [*options, "-Xexplicit-api=strict", "-module-name", module])
                and self.compile(f"{module}/{TESTS}", tests, for_tests,
                                 [*options, friend, "-module-name", f"{module}_test"])):
            return None
        sources = ROOT / module / TESTS
        for file in sorted(sources.rglob("*Test.kt")):
            name = ".".join(file.relative_to(sources).with_suffix("").parts)
            self.step(file.relative_to(ROOT).as_posix(),
                      self.java([tests, *for_tests], "org.junit.runner.JUnitCore", name),
                      self.environment | {"HOME": str(BUILD / "home")}, r"\nOK \((\d+) tests?\)\n", "Kotlin tests")
        return [tests, *for_tests]

    def python(self, script: str, *arguments: object) -> None:
        self.step(script, [sys.executable, script, *arguments], self.environment, r"(?:^|\n)PASS (\d+) checks\n$",
                  "Python checks")

def main() -> int:
    parser = argparse.ArgumentParser(description="Builds what does without Android, and tests it.")
    parser.add_argument("--ombre", default="~/ombre", metavar="FOLDER",
                        help="Ombre's source folder, built in build/release (default: ~/ombre)")
    parser.add_argument("--no-wallet", action="store_true",
                        help="leave out all that needs Ombre's source, wallet, node or library")
    parser.add_argument("--tools", default=get_tools.DEFAULT, metavar="FOLDER",
                        help=f"where tools/get_tools.py put the tools (default: {get_tools.DEFAULT})")
    options = parser.parse_args()
    toolchain = get_tools.Toolchain(options.tools)
    if missing := toolchain.missing():
        sys.exit(f"{', '.join(missing)} not found in {toolchain.folder}; run python3.15 tools/get_tools.py first")
    ombre = Path(options.ombre).expanduser().resolve()
    for file, target in (("bin/ombre-wallet-rpc", "wallet_rpc_server"), ("bin/ombred", "daemon"),
                         ("lib/libwallet_api.a", "wallet_api")):
        if not options.no_wallet and not (ombre / "build/release" / file).is_file():
            sys.exit(f"{ombre}/build/release/{file} not found. Name Ombre's source folder with --ombre, use --no-wallet, "
                     f"or build it: cmake --build {ombre}/build/release --target {target}")

    begin, runner = time.monotonic(), Runner(toolchain)
    for folder in ("classes", "tmp", "home"):
        shutil.rmtree(BUILD / folder, ignore_errors=True)
        (BUILD / folder).mkdir(parents=True)
    runner.python("tests/build_files.py")
    core = runner.kotlin("core", [], [])
    json = [toolchain.path("serialization-core"), toolchain.path("serialization-json")]
    plugin = f"-Xplugin={toolchain.kotlin('kotlinx-serialization-compiler-plugin')[0]}"
    logic = runner.kotlin("logic", [BUILD / "classes/core", *json], [plugin]) if core else None
    parts = [BUILD / "classes/logic", BUILD / "classes/core"]
    bridge = runner.kotlin("bridge", parts, [], *json) if logic else None
    runner.python("tests/reference.py")
    if not options.no_wallet:
        runner.python("tests/wallet_check.py", ombre)
        if logic:
            runner.python("tests/node_check.py", ombre, toolchain.java, os.pathsep.join(map(str, logic)))
        build = [sys.executable, "tools/build_bridge.py", "--ombre", ombre, "--tools", toolchain.folder]
        if runner.step("bridge/src/main/cpp (build)", build, runner.environment) and bridge:
            runner.python("tests/bridge_check.py", ombre, toolchain.java, os.pathsep.join(map(str, bridge)))
    if runner.failed:
        print(f"FAIL: {', '.join(runner.failed)}")
        return 1
    totals = " and ".join(f"{count} {kind}" for kind, count in runner.passed.items())
    print(f"PASS: {totals} in {time.monotonic() - begin:.0f} s, peak memory {runner.megabytes:.0f} MB")
    return 0

if __name__ == "__main__":
    for number in (signal.SIGTERM, signal.SIGHUP):   # so that run() can clean up
        signal.signal(number, lambda received, _: sys.exit(128 + received))
    try:
        sys.exit(main())
    except KeyboardInterrupt:
        sys.exit(130)
