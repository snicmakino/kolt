param(
    [Parameter(Mandatory)]
    [string]$InstallDirectory
)

$ErrorActionPreference = 'Stop'
$config = Get-Content -Raw -LiteralPath (Join-Path $PSScriptRoot '../kolt.toml')
$kotlin = [regex]::Match($config, '(?m)^\[kotlin\]\r?\nversion = "([^"]+)"')
if (!$kotlin.Success) { throw 'Missing [kotlin] version in kolt.toml' }
$version = $kotlin.Groups[1].Value
$asset = "kotlin-native-prebuilt-$version-windows-x86_64.zip"
$url = "https://repo.maven.apache.org/maven2/org/jetbrains/kotlin/kotlin-native-prebuilt/$version/$asset"
$archive = Join-Path $InstallDirectory $asset
Invoke-WebRequest -Uri $url -OutFile $archive
$checksum = (Invoke-RestMethod -Uri "$url.sha1").Trim()
if ((Get-FileHash -Algorithm SHA1 -LiteralPath $archive).Hash -ne $checksum) {
    throw 'Kotlin/Native archive checksum mismatch'
}
tar.exe -xf $archive -C $InstallDirectory
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
Join-Path $InstallDirectory "kotlin-native-prebuilt-windows-x86_64-$version"
