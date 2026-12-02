param(
    [Parameter(Mandatory)]
    [string]$MingwPrefix
)

$ErrorActionPreference = 'Stop'
$mingw = (Resolve-Path -LiteralPath $MingwPrefix).Path
$prefix = Join-Path $PSScriptRoot '../build/mingw64'
New-Item -ItemType Directory -Force -Path "$prefix/include", "$prefix/lib", "$prefix/bin", "$prefix/licenses" | Out-Null
Copy-Item -LiteralPath "$mingw/include/curl" -Destination "$prefix/include" -Recurse -Force
Copy-Item -LiteralPath "$mingw/include/archive.h", "$mingw/include/archive_entry.h" -Destination "$prefix/include"
Copy-Item -LiteralPath "$mingw/lib/libcurl.dll.a", "$mingw/lib/libarchive.dll.a" -Destination "$prefix/lib"
Get-ChildItem -File -LiteralPath "$mingw/bin" -Filter '*.dll' | Copy-Item -Destination "$prefix/bin"
Get-ChildItem -LiteralPath "$mingw/share/licenses" | Copy-Item -Destination "$prefix/licenses" -Recurse -Force
