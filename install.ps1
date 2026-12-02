param(
    [string]$Archive,
    [string]$HomeDirectory = $(if ($env:HOME) { $env:HOME } else { $env:USERPROFILE }),
    [switch]$NoPath
)

$ErrorActionPreference = 'Stop'
$architecture = if ($env:PROCESSOR_ARCHITEW6432) { $env:PROCESSOR_ARCHITEW6432 } else { $env:PROCESSOR_ARCHITECTURE }
if ($architecture -ne 'AMD64') { throw 'This installer requires Windows x64.' }
if (!$HomeDirectory) { throw 'Cannot determine the home directory.' }

$homePath = (Resolve-Path -LiteralPath $HomeDirectory).Path
$share = Join-Path $homePath '.local/share/kolt'
$bin = Join-Path $homePath '.local/bin'
New-Item -ItemType Directory -Force -Path $share, $bin | Out-Null
$stage = (New-Item -ItemType Directory -Path (Join-Path $share ".install-$PID")).FullName

try {
    if (!$Archive) {
        $release = Invoke-RestMethod -Uri 'https://api.github.com/repos/snicmakino/kolt/releases/latest'
        if ($release.tag_name -cnotmatch '^v(\d+\.\d+\.\d+)$') { throw 'Expected a stable kolt release.' }
        $selectedVersion = $Matches[1]
        $manifest = Invoke-WebRequest -UseBasicParsing -Uri 'https://raw.githubusercontent.com/snicmakino/kolt/main/YANKED'
        $manifestText = ([string]$manifest.Content).TrimEnd("`r", "`n")
        $entries = if ($manifestText) { $manifestText -split '\r?\n' } else { @() }
        foreach ($entry in $entries) {
            $fields = $entry -split "`t"
            if ($fields.Count -ne 3 -or '' -in $fields -or $entry -ne $entry.Trim()) {
                throw 'Invalid YANKED manifest.'
            }
            if ($fields[0] -eq $selectedVersion) {
                $message = "kolt $selectedVersion was yanked. Use $($fields[1]) instead. $($fields[2])"
                if ($env:KOLT_ALLOW_YANKED -ne '1') { throw $message }
                Write-Warning $message
            }
        }
        $expectedName = "kolt-$selectedVersion-windows-x64.tar.gz"
        foreach ($name in $expectedName, "$expectedName.sha256") {
            $asset = $release.assets | Where-Object name -eq $name | Select-Object -First 1
            if (!$asset) { throw "Missing release asset: $name" }
            Invoke-WebRequest -UseBasicParsing -Uri $asset.browser_download_url -OutFile (Join-Path $stage $name)
        }
        $Archive = Join-Path $stage $expectedName
    }
    $Archive = (Resolve-Path -LiteralPath $Archive).Path
    $assetName = Split-Path -Leaf $Archive
    if ($assetName -cnotmatch '^kolt-(\d+\.\d+\.\d+(?:-(?:rc|beta)\.[1-9][0-9]*)?)-windows-x64\.tar\.gz$') {
        throw "Unexpected archive name: $assetName"
    }
    $version = $Matches[1]
    $hashText = Get-Content -LiteralPath "$Archive.sha256" -Raw
    if ($hashText -notmatch '\A\s*([0-9a-fA-F]{64})(?:\s|\z)' -or
        (Get-FileHash -LiteralPath $Archive -Algorithm SHA256).Hash -ne $Matches[1]) {
        throw "SHA-256 verification failed for $assetName"
    }

    & tar.exe -xzf $Archive -C $stage
    if ($LASTEXITCODE -ne 0) { throw "Extraction failed for $assetName" }
    $payload = Join-Path $stage "kolt-$version-windows-x64"
    if ((Get-Content -LiteralPath "$payload/VERSION" -Raw).Trim() -ne $version -or
        !(Test-Path -LiteralPath "$payload/bin/kolt.exe" -PathType Leaf)) {
        throw 'The Windows release payload is incomplete.'
    }

    $destination = Join-Path $share $version
    if (!(Test-Path -LiteralPath $destination)) {
        Move-Item -LiteralPath $payload -Destination $destination
    }
    if ((Get-Content -LiteralPath "$destination/VERSION" -Raw).Trim() -ne $version -or
        !(Test-Path -LiteralPath "$destination/bin/kolt.exe" -PathType Leaf)) {
        throw "The installed version is incomplete at $destination"
    }

    $launcher = Join-Path $bin 'kolt.cmd'
    @'
@echo off
setlocal DisableDelayedExpansion
set "kolt_home=%~dp0..\share\kolt"
set /p "kolt_version="<"%kolt_home%\current"
if not defined kolt_version exit /b 1
"%kolt_home%\%kolt_version%\bin\kolt.exe" %*
exit /b %ERRORLEVEL%
'@ | Set-Content -LiteralPath $launcher -Encoding ascii

    $current = Join-Path $share 'current'
    $pointer = Join-Path $stage 'current'
    Set-Content -LiteralPath $pointer -Value $version -Encoding ascii
    if ([IO.File]::Exists($current)) {
        [IO.File]::Replace($pointer, $current, (Join-Path $stage 'previous'))
    } else {
        [IO.File]::Move($pointer, $current)
    }

    if (!$NoPath) {
        $userPath = [Environment]::GetEnvironmentVariable('Path', 'User')
        $paths = @($userPath -split ';' | Where-Object { $_ })
        if ($bin -notin $paths) {
            [Environment]::SetEnvironmentVariable('Path', (($paths + $bin) -join ';'), 'User')
        }
        if ($bin -notin ($env:Path -split ';')) { $env:Path = "$bin;$env:Path" }
    }
    Write-Host "Installed kolt $version. Start a new shell to use kolt from PATH."
} finally {
    $resolvedStage = (Resolve-Path -LiteralPath $stage).Path
    $resolvedShare = (Resolve-Path -LiteralPath $share).Path
    if ((Split-Path -Parent $resolvedStage) -eq $resolvedShare -and
        (Split-Path -Leaf $resolvedStage) -eq ".install-$PID") {
        Remove-Item -LiteralPath $resolvedStage -Recurse -Force
    }
}
