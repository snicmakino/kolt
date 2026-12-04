param(
    [Parameter(Mandatory)]
    [string]$Pacman,

    [Parameter(Mandatory)]
    [string]$WorkDirectory,

    [Parameter(Mandatory)]
    [string[]]$Packages
)

# Prints "name version" for every package that installing $Packages into an
# empty MINGW64 prefix pulls from the mingw64 repository right now. The
# throwaway database keeps packages already installed alongside $Pacman from
# hiding dependencies.
$ErrorActionPreference = 'Stop'
$work = (New-Item -ItemType Directory -Force -Path (Join-Path $WorkDirectory 'mingw-resolve')).FullName -replace '\\', '/'
New-Item -ItemType Directory -Force -Path "$work/db/local" | Out-Null
# No signature checks: the result only selects a cache entry, and every entry
# was staged from a setup-msys2 install that checked them.
@'
[options]
Architecture = auto
SigLevel = Never

[mingw64]
Server = https://mirror.msys2.org/mingw/$repo/
Server = https://repo.msys2.org/mingw/$repo/
'@ | Set-Content -LiteralPath "$work/pacman.conf" -Encoding ascii

$common = '--config', "$work/pacman.conf", '--dbpath', "$work/db", '--logfile', "$work/pacman.log", '--noconfirm'
& $Pacman @common -Sy | Out-Host
if ($LASTEXITCODE -ne 0) { throw "pacman -Sy exited with $LASTEXITCODE" }
$resolved = & $Pacman @common -Sp --print-format '%n %v' @Packages
if ($LASTEXITCODE -ne 0) { throw "pacman -Sp exited with $LASTEXITCODE" }
$resolved | Sort-Object
