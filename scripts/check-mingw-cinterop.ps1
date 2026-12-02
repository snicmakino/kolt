param(
    [Parameter(Mandatory)]
    [string]$KonanHome,

    [Parameter(Mandatory)]
    [string]$MingwPrefix
)

$ErrorActionPreference = 'Stop'
$konanBin = (Resolve-Path -LiteralPath (Join-Path $KonanHome 'bin')).Path
$mingw = (Resolve-Path -LiteralPath $MingwPrefix).Path
$previousPath = $env:Path

Push-Location (Join-Path $PSScriptRoot '..')
try {
    $prefix = 'build/mingw64'
    $output = 'build/mingw-cinterop-smoke'
    New-Item -ItemType Directory -Force -Path "$prefix/include", "$prefix/lib", $output | Out-Null
    Copy-Item -LiteralPath "$mingw/include/curl" -Destination "$prefix/include" -Recurse -Force
    Copy-Item -LiteralPath "$mingw/include/archive.h", "$mingw/include/archive_entry.h" -Destination "$prefix/include"
    Copy-Item -LiteralPath "$mingw/lib/libcurl.dll.a", "$mingw/lib/libarchive.dll.a" -Destination "$prefix/lib"

    $libraries = @()
    foreach ($name in 'libcurl', 'libarchive', 'un', 'selfexe') {
        Write-Host "Generating $name.klib for mingw_x64"
        & "$konanBin/cinterop.bat" -target mingw_x64 -def "src/nativeInterop/cinterop/$name.def" -o "$output/$name"
        if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
        $libraries += '-library', "$output/$name.klib"
    }

    Write-Host 'Linking the Windows cinterop smoke executable'
    & "$konanBin/konanc.bat" -target mingw_x64 'test/fixtures/mingw-cinterop/Main.kt' @libraries -o "$output/cinterop-smoke"
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

    $env:Path = "$mingw/bin;$previousPath"
    & "./$output/cinterop-smoke.exe"
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
} finally {
    $env:Path = $previousPath
    Pop-Location
}
