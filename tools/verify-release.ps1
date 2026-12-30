param(
    [Parameter(Mandatory)][string]$ExpectedCertificateSha256,
    [string]$Apk = "$PSScriptRoot\..\dist\v1.0.0\PictLeaf-v1.0.0.apk",
    [string]$BuildToolsVersion = '36.1.0',
    [string]$SdkPath = ($env:ANDROID_HOME, $env:ANDROID_SDK_ROOT | Where-Object { $_ } | Select-Object -First 1)
)
$ErrorActionPreference = 'Stop'
& python -I "$PSScriptRoot\release.py" verify $Apk $ExpectedCertificateSha256 $BuildToolsVersion "sdk=$SdkPath"
exit $LASTEXITCODE
