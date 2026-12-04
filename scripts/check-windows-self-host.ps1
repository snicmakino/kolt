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

. (Join-Path $PSScriptRoot 'windows-deadline.ps1')
$started = Get-Date

# Each step gets a deadline so that a hang leaves diagnostics/<step>/ behind
# (#594). Passing runs take about 6 minutes for the self-build, 3 for the
# self-tests and under 2 for each fixture step; fixture builds get 10 because
# the first one downloads kotlinc and every dependency into the fresh cache.
# Every deadline is also capped by a script budget that leaves the job's
# 35-minute timeout room for the earlier steps, the diagnostics and the upload.
$budgetSeconds = 28 * 60
function Invoke-Kolt([string]$Executable, [string[]]$Command, [string]$LogName, [int]$TimeoutMinutes) {
    $step = [IO.Path]::GetFileNameWithoutExtension($LogName)
    $remaining = [int]($budgetSeconds - ((Get-Date) - $started).TotalSeconds)
    if ($remaining -le 0) { throw "no time left in the $($budgetSeconds / 60)-minute budget for $step" }
    Invoke-WithDeadline -Executable $Executable -Arguments $Command -LogPath (Join-Path $work $LogName) `
        -TimeoutSeconds ([Math]::Min($TimeoutMinutes * 60, $remaining)) `
        -DiagnosticsDirectory (Join-Path $work "diagnostics/$step") `
        -DaemonDirectory (Join-Path $env:HOME '.kolt/daemon') -Since $started
}

Push-Location $repo
try {
    $build = Invoke-Kolt "$client/kolt.exe" @('build', '--target=mingwX64') 'self-build.log' 15
    if ($build -notmatch 'starting native compiler daemon' -or $build -match 'falling back to subprocess') {
        throw 'Native self-build did not use the compiler daemon'
    }
    $kolt = Join-Path $repo 'build/debug/mingwX64/kolt.exe'
    $tests = Invoke-Kolt $kolt @('test') 'self-test.log' 10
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
        $build = Invoke-Kolt $kolt (@('build') + $options) "$mode-build.log" 10
        $test = Invoke-Kolt $kolt (@('test') + $options) "$mode-test.log" 5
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
