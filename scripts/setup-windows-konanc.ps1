param(
    [Parameter(Mandatory)]
    [string]$InstallDirectory
)

$ErrorActionPreference = 'Stop'
$config = Get-Content -Raw -LiteralPath (Join-Path $PSScriptRoot '../kolt.toml')
$kotlin = [regex]::Match($config, '(?m)^\[kotlin\]\r?\nversion = "([^"]+)"')
if (!$kotlin.Success) { throw 'Missing [kotlin] version in kolt.toml' }
$version = $kotlin.Groups[1].Value
$oldAsset = "kotlin-native-prebuilt-windows-x86_64-$version.zip"
$newAsset = "kotlin-native-prebuilt-$version-windows-x86_64.zip"
$baseUrl = "https://github.com/JetBrains/kotlin/releases/download/v$version"
$workspace = Join-Path $InstallDirectory "konanc-install-$([guid]::NewGuid().ToString('N'))"
New-Item -ItemType Directory -Path $workspace | Out-Null
try {
    $archive = Join-Path $workspace 'archive.zip'
    $useApi = $false
    try {
        Invoke-WebRequest -Uri "$baseUrl/$oldAsset" -OutFile $archive
    } catch {
        if ([int]$_.Exception.Response.StatusCode -ne 404) { throw }
        try {
            Invoke-WebRequest -Uri "$baseUrl/$newAsset" -OutFile $archive
        } catch {
            if ([int]$_.Exception.Response.StatusCode -eq 404) {
                throw "Neither konanc archive exists: $oldAsset or $newAsset (HTTP 404)"
            }
            throw
        }
        $useApi = $true
    }

    if ($useApi) {
        $apiUrl = "https://api.github.com/repos/JetBrains/kotlin/releases/tags/v$version"
        try {
            $release = Invoke-RestMethod -Uri $apiUrl -Headers @{ 'User-Agent' = 'kolt' }
        } catch {
            $status = [int]$_.Exception.Response.StatusCode
            if ($status -in @(403, 429)) {
                throw "GitHub release API rejected konanc checksum request (HTTP $status; access denied or rate limit exceeded)"
            }
            throw
        }
        $assets = @($release.assets | Where-Object { $_.name -ceq $newAsset })
        if ($assets.Count -ne 1 -or $assets[0].digest -isnot [string] -or
            $assets[0].digest -cnotmatch '^sha256:([0-9a-fA-F]{64})$') {
            throw "Expected exactly one asset with a valid SHA256 digest for $newAsset"
        }
        $checksum = $Matches[1]
    } else {
        $checksum = ((Invoke-RestMethod -Uri "$baseUrl/$oldAsset.sha256").Trim() -split '\s+')[0]
    }
    if ((Get-FileHash -Algorithm SHA256 -LiteralPath $archive).Hash -ne $checksum) {
        throw 'Kotlin/Native archive SHA256 mismatch'
    }

    $extract = Join-Path $workspace 'extract'
    New-Item -ItemType Directory -Path $extract | Out-Null
    & tar.exe -xf $archive -C $extract | Out-Host
    if ($LASTEXITCODE -ne 0) { throw "Kotlin/Native extraction failed with exit code $LASTEXITCODE" }
    $directories = @(Get-ChildItem -Directory -Force -LiteralPath $extract)
    if ($directories.Count -ne 1) {
        throw "Expected exactly one top-level directory in konanc archive, got $($directories.Count)"
    }
    $archiveTopLevelDir = $directories[0].FullName
    if (!(Test-Path -PathType Leaf -LiteralPath (Join-Path $archiveTopLevelDir 'bin/konanc'))) {
        throw 'konanc binary not found in extracted directory'
    }
    $konanHome = Join-Path $InstallDirectory "konanc-$version-$([guid]::NewGuid().ToString('N'))"
    Move-Item -LiteralPath $archiveTopLevelDir -Destination $konanHome
    [pscustomobject]@{ Home = $konanHome; Version = $version }
} finally {
    Remove-Item -Recurse -Force -LiteralPath $workspace -ErrorAction Continue
}
