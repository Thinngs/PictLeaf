"""Windows release checks shared by both PowerShell entry points."""
import hashlib
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
import zipfile

ROOT = Path(__file__).resolve().parents[1]
PACKAGE = "com.eidric.imagetopdf"
VERSION = "1.0.0"
CODE = 1
CERT = "a5b8a87fd0410f9015d2fd1b739a788c2834e2db4771f4796c6771c82dd9912b"


def require(ok, reason):
    if not ok:
        raise ValueError(reason)


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def run(*args, expected=(0,)):
    result = subprocess.run(args, stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
    output = result.stdout.decode("utf8", errors="replace")
    require(result.returncode in expected, f"{args[0]} failed ({result.returncode}): {output}")
    return result.returncode, output


def payload(apk, unsigned):
    require(apk.is_file() and apk.suffix.lower() == ".apk", "Missing or invalid APK")
    data = apk.read_bytes()
    with zipfile.ZipFile(apk) as archive:
        names = archive.namelist()
        require(len(names) == len(set(names)), "Duplicate ZIP entries")
        if unsigned:
            require(b"APK Sig Block 42" not in data[archive.start_dir-16:archive.start_dir],
                    "APK signing block present")
        hashes = {}
        for name in names:
            content = archive.read(name)  # also checks CRC
            if re.fullmatch(r"META-INF/(MANIFEST\.MF|[^/]+\.(SF|RSA|DSA|EC))", name, re.I):
                require(not unsigned, "JAR signature metadata present")
            else:
                hashes[name] = hashlib.sha256(content).hexdigest()
        require({"AndroidManifest.xml", "classes.dex", "resources.arsc"} <= hashes.keys(),
                "Incomplete APK")
        for file in (ROOT / "app/src/main/assets/licenses").glob("*.txt"):
            require(hashes.get("assets/licenses/" + file.name) == digest(file),
                    f"License mismatch: {file.name}")
        return hashes


def main(mode, source, fingerprint, version, sdk, *options):
    expected = fingerprint.replace(":", "").lower()
    require(re.fullmatch("[a-f0-9]{64}", expected), "Invalid fingerprint")
    require(re.fullmatch(r"\d+\.\d+\.\d+", version), "Specify stable Build Tools")
    require(sdk[4:], "Set ANDROID_HOME or pass -SdkPath")
    tools = Path(sdk[4:]).resolve() / "build-tools" / version
    align, aapt, jar = [tools / p for p in ("zipalign.exe", "aapt2.exe", "lib/apksigner.jar")]
    require(all(p.is_file() for p in (align, aapt, jar)), f"Incomplete Build Tools: {tools}")
    java = Path(os.environ["JAVA_HOME"]) / "bin/java.exe" if os.getenv("JAVA_HOME") else "java"
    signer = [java, "-jar", jar]
    apk = Path(source).absolute()

    def inspect(path, unsigned=False):
        hashes = payload(path, unsigned)
        _, info = run(aapt, "dump", "badging", path)
        require(f"package: name='{PACKAGE}' versionCode='{CODE}' versionName='{VERSION}'" in info
                and "SdkVersion:'26'" in info and "targetSdkVersion:'37'" in info
                and "application-debuggable" not in info and "instrumentation:" not in info
                and "application-testOnly" not in info, "Unexpected manifest or debug APK")
        permissions = re.findall(r"(?m)^uses-permission[^:]*: name='([^']+)'", info)
        require(permissions == [PACKAGE + ".DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION"],
                "Unexpected permissions")
        status, report = run(*signer, "verify", "--verbose", "--print-certs", path, expected=(0, 1))
        if unsigned:
            errors = [s for s in report.splitlines() if s.startswith("ERROR:")]
            require(status == 1 and "DOES NOT VERIFY" in report
                    and errors == ["ERROR: Missing META-INF/MANIFEST.MF"],
                    "Cannot establish unsigned state: " + report)
        else:
            require(status == 0, report)
            print(report)
            require(re.findall(r"signer #\d+ certificate sha-256 digest: (\w+)", report.lower())
                    == [expected] and "Android Debug" not in report,
                    "Certificate mismatch")
            run(align, "-c", "-P", "16", "4", path)
        return hashes

    def checksum(path, name):
        return f"{digest(path)}  {name}\n".encode("ascii")

    def verify(path):
        inspect(path)
        line = checksum(path, path.name)
        require(Path(str(path) + ".sha256").read_bytes() == line, "Checksum mismatch")
        print(line.decode().strip())

    if mode == "verify":
        return verify(apk)

    key, alias, directory, pin = options
    test = mode == "test"
    require(test or (mode == "sign" and expected == CERT), "Production fingerprint required")
    require(test or sys.stdin.isatty(), "Use an interactive terminal")
    require(Path(key).is_file() and alias.strip(), "Missing keystore or alias")
    out = Path(directory).resolve()
    name = "test-only.apk" if test else f"PictLeaf-v{VERSION}.apk"
    target = out / name
    sidecar = out / (name + ".sha256")
    if target.exists():
        verify(target)
        raise ValueError("Existing verified APK preserved")
    require(not sidecar.exists(), "Checksum already exists")
    out.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=out.parent, prefix=".sign-") as tmp:
        original = Path(tmp) / "input.apk"
        shutil.copyfile(apk, original)
        require(pin == "auto" or digest(original) == pin.lower(), "Candidate SHA-256 mismatch")
        before = inspect(original, True)
        if run(align, "-c", "-P", "16", "4", original, expected=(0, 1))[0]:
            aligned = Path(tmp) / "aligned.apk"
            run(align, "-P", "16", "4", original, aligned)
            run(align, "-c", "-P", "16", "4", aligned)
            original = aligned
        signed = Path(tmp) / "signed.apk"
        # Inherit the console directly. Never read or forward a password here.
        subprocess.run([*signer, "sign", "--ks", key, "--ks-key-alias", alias,
                        "--v4-signing-enabled", "false", "--out", signed, original], check=True)
        require(inspect(signed) == before, "APK payload changed")
        line = checksum(signed, name)
        out.mkdir(exist_ok=True)
        # Windows rename fails if the destination appeared during signing.
        staged = Path(tmp) / "checksum"
        staged.write_bytes(line)
        staged.rename(sidecar)
        try:
            signed.rename(target)
        except OSError:
            sidecar.unlink()
            raise
        print(target, line.decode().strip(), sep="\n")


if __name__ == "__main__":
    try:
        main(*sys.argv[1:])
    except (OSError, ValueError, zipfile.BadZipFile, subprocess.CalledProcessError) as exc:
        sys.exit(str(exc))
