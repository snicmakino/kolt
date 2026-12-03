param(
    [Parameter(Mandatory)]
    [string]$ClientDirectory,

    [Parameter(Mandatory)]
    [string]$RuntimeDllDirectory,

    [Parameter(Mandatory)]
    [string]$WorkDirectory
)

$ErrorActionPreference = 'Stop'
$client = (Resolve-Path -LiteralPath $ClientDirectory).Path
$work = (New-Item -ItemType Directory -Path $WorkDirectory).FullName
$env:HOME = Join-Path $work 'k'
$env:JAVA_TOOL_OPTIONS = '"-Duser.home=' + $env:HOME + '"'
$env:Path = "$(Resolve-Path -LiteralPath $RuntimeDllDirectory);$env:Path"
$repo = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot '..')).Path

foreach ($kind in 'jvm', 'native') {
    $stem = "kolt-$kind-compiler-daemon"
    $directory = Join-Path $client "$kind-daemon"
    Get-ChildItem -LiteralPath "$directory/deps" -File | Sort-Object Name |
        ForEach-Object FullName | Set-Content -LiteralPath "$directory/$stem-runtime.classpath"
    $variable = if ($kind -eq 'jvm') { 'KOLT_DAEMON_JAR' } else { 'KOLT_NATIVE_DAEMON_JAR' }
    Set-Item -Path "env:$variable" -Value "$directory/$stem.jar"
}

function Invoke-Kolt([string]$Executable, [string[]]$Command, [string]$LogName) {
    $log = Join-Path $work $LogName
    & $Executable @Command 2>&1 | Tee-Object -FilePath $log | Out-Host
    if ($LASTEXITCODE -ne 0) { throw "kolt $Command failed with exit code $LASTEXITCODE" }
    Get-Content -LiteralPath $log -Raw
}

Push-Location $repo
try {
    $build = Invoke-Kolt "$client/kolt.exe" @('build', '--target=mingwX64') 'self-build.log'
    if ($build -notmatch 'starting native compiler daemon' -or $build -match 'falling back to subprocess') {
        throw 'Native self-build did not use the compiler daemon'
    }
    $kolt = Join-Path $repo 'build/debug/mingwX64/kolt.exe'
    $tests = Invoke-Kolt $kolt @('test') 'self-test.log'
    if ($tests -notmatch '\[ +PASSED +\] [1-9][0-9]+ tests\.' -or $tests -match 'falling back to subprocess') {
        throw 'Native self-tests did not complete through the compiler daemon'
    }
    if (Test-Path -LiteralPath (Join-Path $env:HOME '.konan')) {
        throw 'Native self-build or self-tests created ~/.konan'
    }
} finally {
    Pop-Location
}

foreach ($mode in 'daemon', 'explicit', 'automatic') {
    $project = Join-Path $work "jvm fixture $mode"
    Copy-Item -LiteralPath "$repo/test/fixtures/windows-jvm-daemon" -Destination $project -Recurse
    $options = @()
    if ($mode -eq 'explicit') { $options = @('--no-daemon') }
    if ($mode -eq 'automatic') { $env:KOLT_DAEMON_JAR += '.missing' }

    Push-Location $project
    try {
        $build = Invoke-Kolt $kolt (@('build') + $options) "$mode-build.log"
        $test = Invoke-Kolt $kolt (@('test') + $options) "$mode-test.log"
        if ($test -notmatch '1 tests? successful') { throw "JUnit did not run in $mode mode" }
        foreach ($output in $build, $test) {
            if (($output -match 'falling back to subprocess') -ne ($mode -eq 'automatic')) {
                throw "Unexpected subprocess fallback status in $mode mode"
            }
        }
        if ($mode -eq 'daemon') {
            $log = @(Get-ChildItem -LiteralPath "$env:HOME/.kolt/daemon" -Recurse -File -Filter 'jvm-compiler-daemon*.log')
            if ($log.Count -ne 1 -or @(Select-String -LiteralPath $log[0].FullName -Pattern '"name":"ic.success"').Count -lt 2) {
                throw 'The same JVM daemon did not compile both the application and its tests'
            }
        }
    } finally {
        Pop-Location
    }
}
