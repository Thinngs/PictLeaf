param(
    [Parameter(Mandatory)][string]$KeystorePath,
    [Parameter(Mandatory)][string]$KeyAlias,
    [Parameter(Mandatory)][string]$ExpectedCertificateSha256,
    [string]$UnsignedApk = "$PSScriptRoot\..\app\build\outputs\apk\release\app-release-unsigned.apk",
    [string]$OutputDirectory = "$PSScriptRoot\..\dist\v1.0.0",
    [string]$BuildToolsVersion = '36.1.0',
    [string]$SdkPath = ($env:ANDROID_HOME, $env:ANDROID_SDK_ROOT | Where-Object { $_ } | Select-Object -First 1),
    [string]$UnsignedSha256 = 'auto',
    [switch]$TestOnly
)
$ErrorActionPreference = 'Stop'
$mode = if ($TestOnly) { 'test' } else { 'sign' }
& python -I "$PSScriptRoot\release.py" $mode $UnsignedApk $ExpectedCertificateSha256 $BuildToolsVersion "sdk=$SdkPath" $KeystorePath $KeyAlias $OutputDirectory $UnsignedSha256
exit $LASTEXITCODE
