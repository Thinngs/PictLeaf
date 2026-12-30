# PictLeaf Android releases

Use Windows PowerShell 5.1 or PowerShell 7, Python 3.10+ on PATH, a JDK
compatible with Gradle, and Android SDK platform 37 with stable Build Tools
36.1.0. Set ANDROID_HOME or ANDROID_SDK_ROOT, or pass -SdkPath to both
scripts. Use -BuildToolsVersion to select another installed stable version
that supports 16 KiB page alignment. The scripts use the SDK apksigner JAR
directly through Java, aapt2 and zipalign.

## Freeze and build

Review the release manifest, permissions and licenses. Run unit tests, lint
and the debug instrumentation suite separately. Commit the reviewed changes
and record the clean commit ID. From the project root run

```powershell
git rev-parse HEAD
.\gradlew.bat :app:assembleRelease --console=plain --rerun-tasks --no-build-cache
$apk = (Resolve-Path .\app\build\outputs\apk\release\app-release-unsigned.apk).Path
$hash = (Get-FileHash -LiteralPath $apk -Algorithm SHA256).Hash
$hash
```

Retain the unsigned APK and its hash with the local build record. Rebuild
after any change to the candidate. Review the hash before signing.

## Sign in a private interactive terminal

Keep the original PKCS12 key outside the checkout. Make and verify an
independent secure backup before public release. Never commit private keys
or passwords. Disable transcription and enter passwords only at the
apksigner prompt. Replace the example path with your own key location.

```powershell
$cert = 'A5:B8:A8:7F:D0:41:0F:90:15:D2:FD:1B:73:9A:78:8C:28:34:E2:DB:47:71:F4:79:6C:67:71:C8:2D:D9:91:2B'
.\tools\sign-release.ps1 -KeystorePath 'X:\keys\example.p12' -KeyAlias pictleaf-release -ExpectedCertificateSha256 $cert -UnsignedApk $apk -UnsignedSha256 $hash -OutputDirectory .\dist\v1.0.0
```

Check the exit code before proceeding. The script works on a temporary
copy, aligns before signing if necessary and compares all payload entries.
It checks an existing pair and refuses to overwrite it. For isolated tests
use -TestOnly with a disposable key, a separate output directory and its
own fingerprint. Never distribute test-only.apk.

## Verify and archive

```powershell
$file = '.\dist\v1.0.0\PictLeaf-v1.0.0.apk'
.\tools\verify-release.ps1 -Apk $file -ExpectedCertificateSha256 $cert
if ($LASTEXITCODE) { throw 'Verification failed' }
(Get-FileHash $file -Algorithm SHA256).Hash.ToLowerInvariant()
Get-Content "$file.sha256"
```

The public certificate fingerprint identifies the signer across releases.
The checksum identifies the exact signed file and must match the first
field of its sidecar. Keep the verification output with the commit and
test results. Distribute only the verified APK and its ASCII checksum.
Never realign or edit a signed APK.

Test cold start, export and same-version reinstall on a dedicated emulator.
A debug certificate normally prevents an in-place release install. Use an
isolated emulator or remove the debug build only if its data is disposable.
Debug instrumentation does not exercise the signed release.

For updates keep the application ID and signing identity, increment
versionCode, update versionName and synchronize VERSION, CODE in release.py
and both scripts' default paths. Review the permission allowlist and SDK
checks if they change. Test an upgrade from the previous published version
with representative saved data.
