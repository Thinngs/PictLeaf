"""Install both Debug APKs and run instrumented tests on one named emulator."""
import argparse
import os
from pathlib import Path
import re
import subprocess
import sys

ROOT = Path(__file__).resolve().parents[1]
PACKAGE = "com.eidric.imagetopdf"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True)
    parser.add_argument("--avd", required=True)
    parser.add_argument("--class-filter", default=".*", help="Regex matching fully qualified class names")
    parser.add_argument("--timeout", type=int, default=240, help="Seconds per test class")
    args = parser.parse_args()
    if not re.fullmatch(r"emulator-\d+", args.serial):
        parser.error("An explicit emulator serial is required")
    sdk = os.getenv("ANDROID_HOME") or os.getenv("ANDROID_SDK_ROOT")
    adb = [str(Path(sdk) / "platform-tools/adb") if sdk else "adb", "-s", args.serial]

    def run(*command):
        return subprocess.check_output(adb + list(command), timeout=90, text=True).strip()

    if run("emu", "avd", "name").splitlines()[0] != args.avd or run(
        "shell", "getprop", "ro.kernel.qemu"
    ) != "1":
        parser.error("Unexpected emulator")
    classes = []
    for path in sorted((ROOT / "app/src/androidTest").rglob("*.kt")):
        source = path.read_text(encoding="utf-8")
        if "@Test" not in source:
            continue
        package = re.search(r"(?m)^package ([\w.]+)", source)[1]
        name = package + "." + path.stem
        if re.search(args.class_filter, name):
            classes.append(name)
    if not classes:
        parser.error("No test classes selected")
    for apk in ("debug/app-debug.apk", "androidTest/debug/app-debug-androidTest.apk"):
        if "Success" not in run("install", "-r", "-t", str(ROOT / "app/build/outputs/apk" / apk)):
            sys.exit(f"Installation failed for {apk}")
    logs = ROOT / "app/build/reports/emulator" / args.serial
    logs.mkdir(parents=True, exist_ok=True)
    failed = []
    passed = 0
    for name in classes:
        print(name, flush=True)
        log = logs / (name + ".txt")
        command = ["shell", "am", "instrument", "-w", "-r", "-e", "class", name,
                   PACKAGE + ".test/androidx.test.runner.AndroidJUnitRunner"]
        try:
            with log.open("wb") as output:
                result = subprocess.run(adb + command, stdout=output, stderr=subprocess.STDOUT,
                                        timeout=args.timeout)
        except subprocess.TimeoutExpired:
            print("Timeout, see", log)
            run("shell", "am", "force-stop", PACKAGE)
            failed.append(name)
            continue
        report = log.read_text(encoding="utf-8", errors="replace")
        count = re.search(r"OK \((\d+) tests?\)", report)
        completed = len(re.findall(r"INSTRUMENTATION_STATUS_CODE: 0\b", report))
        if (result.returncode or not count or not completed or completed != int(count[1])
                or "INSTRUMENTATION_STATUS_CODE: -" in report or "INSTRUMENTATION_CODE: -1" not in report):
            failed.append(name)
            print("Failed or incomplete, see", log, flush=True)
        else:
            passed += completed
            print("Passed", completed, flush=True)
    print("Passed in successful classes", passed, "Failed classes", failed)
    return int(bool(failed))


if __name__ == "__main__":
    sys.exit(main())
