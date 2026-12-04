[CmdletBinding()]
param(
    # Native: an extracted release tree whose kolt.exe builds HEAD, so this
    # job does not wait for the cross-build.
    [Parameter(Mandatory, ParameterSetName = 'Native')]
    [string]$BootstrapDirectory,

    # JVM: the cross-built HEAD kolt.exe and JVM daemon (mingw64-client).
    [Parameter(Mandatory, ParameterSetName = 'Jvm')]
    [string]$ClientDirectory,

    [Parameter(Mandatory)]
    [string]$RuntimeDllDirectory,

    [Parameter(Mandatory)]
    [string]$WorkDirectory
)

$ErrorActionPreference = 'Stop'
$work = (New-Item -ItemType Directory -Path $WorkDirectory).FullName
$env:HOME = Join-Path $work 'k'
$env:JAVA_TOOL_OPTIONS = '"-Duser.home=' + $env:HOME + '"'
$env:Path = "$(Resolve-Path -LiteralPath $RuntimeDllDirectory);$env:Path"
$repo = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot '..')).Path

. (Join-Path $PSScriptRoot 'windows-deadline.ps1')
$started = Get-Date

# Each step gets a deadline so that a hang leaves diagnostics/<step>/ behind
# (#594). Passing native runs take about 6 minutes for the self-build, 1 for
# the daemon jar and 2 for the self-tests; JVM fixture builds take under 2
# and get 10 because the first one downloads the JDK, kotlinc and every
# dependency into the fresh cache. The budget leaves the job's timeout room
# for the earlier steps, the diagnostics and the upload.
$budgetSeconds = if ($PSCmdlet.ParameterSetName -eq 'Native') { 28 * 60 } else { 13 * 60 }
function Invoke-Kolt([string]$Executable, [string[]]$Command, [string]$LogName, [int]$TimeoutMinutes) {
    $step = [IO.Path]::GetFileNameWithoutExtension($LogName)
    $remaining = [int]($budgetSeconds - ((Get-Date) - $started).TotalSeconds)
    if ($remaining -le 0) { throw "no time left in the $($budgetSeconds / 60)-minute budget for $step" }
    Invoke-WithDeadline -Executable $Executable -Arguments $Command -LogPath (Join-Path $work $LogName) `
        -TimeoutSeconds ([Math]::Min($TimeoutMinutes * 60, $remaining)) `
        -DiagnosticsDirectory (Join-Path $work "diagnostics/$step") `
        -DaemonDirectory (Join-Path $env:HOME '.kolt/daemon') -Since $started
}

if ($PSCmdlet.ParameterSetName -eq 'Native') {
    $bootstrap = Join-Path (Resolve-Path -LiteralPath $BootstrapDirectory).Path 'bin/kolt.exe'
    $kolt = Join-Path $repo 'build/debug/mingwX64/kolt.exe'
    $stem = 'kolt-native-compiler-daemon'
    Push-Location $repo
    try {
        # The release's daemons may predate HEAD's Windows daemon fixes, and
        # a daemon left running would serve HEAD's requests on the same socket.
        # A release without -Xkonan-data-dir (#563) would put its
        # Kotlin/Native data in ~/.konan, which HEAD's kolt must not create.
        $env:KONAN_DATA_DIR = Join-Path $work 'konan'
        Invoke-Kolt $bootstrap @('build', '--target=mingwX64', '--no-daemon') 'self-build.log' 15 | Out-Null
        Remove-Item Env:KONAN_DATA_DIR
        Push-Location $stem
        try {
            Invoke-Kolt $kolt @('build', '--no-daemon') 'native-daemon-build.log' 10 | Out-Null
        } finally {
            Pop-Location
        }
        $env:KOLT_NATIVE_DAEMON_JAR = "$repo/$stem/build/debug/$stem.jar"
        $tests = Invoke-Kolt $kolt @('test') 'self-test.log' 10
        if ($tests -notmatch 'starting native compiler daemon' -or $tests -match 'falling back to subprocess' -or
            $tests -notmatch '\[ +PASSED +\] [1-9][0-9]+ tests\.') {
            throw 'Native self-tests did not complete through the HEAD compiler daemon'
        }
    } finally {
        Pop-Location
    }
    if (Test-Path -LiteralPath (Join-Path $env:HOME '.konan')) {
        throw 'Native self-build or self-tests created ~/.konan'
    }
    return
}

$client = (Resolve-Path -LiteralPath $ClientDirectory).Path
$kolt = Join-Path $client 'kolt.exe'
$stem = 'kolt-jvm-compiler-daemon'
$directory = Join-Path $client 'jvm-daemon'
Get-ChildItem -LiteralPath "$directory/deps" -File | Sort-Object Name |
    ForEach-Object FullName | Set-Content -LiteralPath "$directory/$stem-runtime.classpath"
$env:KOLT_DAEMON_JAR = "$directory/$stem.jar"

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
