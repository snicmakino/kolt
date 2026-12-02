param(
    [Parameter(Mandatory)]
    [string]$ClientDirectory,

    [Parameter(Mandatory)]
    [string]$KonanHome,

    [Parameter(Mandatory)]
    [string]$RuntimeDllDirectory
)

$ErrorActionPreference = 'Stop'
$client = (Resolve-Path -LiteralPath $ClientDirectory).Path
$kolt = Join-Path $client 'kolt.exe'
$env:Path = "$(Resolve-Path -LiteralPath $RuntimeDllDirectory);$env:Path"
$env:HOME = Join-Path $env:RUNNER_TEMP 'k'
$toolchains = Join-Path $env:HOME '.kolt/toolchains'
$version = (Split-Path -Leaf $KonanHome) -replace '^kotlin-native-prebuilt-windows-x86_64-', ''
New-Item -ItemType Directory -Force -Path "$toolchains/jdk", "$toolchains/konanc" | Out-Null
New-Item -ItemType Junction -Path "$toolchains/jdk/25" -Target $env:JAVA_HOME | Out-Null
New-Item -ItemType Junction -Path "$toolchains/konanc/$version" -Target $KonanHome | Out-Null

$daemon = Join-Path $client 'native-daemon/kolt-native-compiler-daemon.jar'
$manifest = Join-Path $client 'native-daemon/kolt-native-compiler-daemon-runtime.classpath'
Get-ChildItem -File -LiteralPath (Join-Path $client 'native-daemon/deps') |
    Sort-Object Name |
    ForEach-Object FullName |
    Set-Content -LiteralPath $manifest
$env:KOLT_NATIVE_DAEMON_JAR = $daemon

function Invoke-Kolt {
    Write-Host "Running kolt $args"
    $start = [System.Diagnostics.ProcessStartInfo]::new($kolt)
    $start.WorkingDirectory = (Get-Location).Path
    $start.UseShellExecute = $false
    $start.CreateNoWindow = $true
    $start.RedirectStandardOutput = $true
    $start.RedirectStandardError = $true
    foreach ($arg in $args) { $start.ArgumentList.Add($arg) }
    $process = [System.Diagnostics.Process]::Start($start)
    try {
        $stdout = $process.StandardOutput.ReadToEndAsync()
        $stderr = $process.StandardError.ReadToEndAsync()
        if (!$process.WaitForExit(420000)) {
            $process.Kill($true)
            throw "kolt $args timed out"
        }
        if (![System.Threading.Tasks.Task]::WaitAll(@($stdout, $stderr), 5000)) {
            throw "kolt $args exited while a child still held its output pipes"
        }
        $output = $stdout.Result + "`n" + $stderr.Result
        Write-Host $output
        if ($process.ExitCode -ne 0) { throw "kolt $args exited with $($process.ExitCode)" }
        $output
    } finally {
        $process.Dispose()
    }
}

$fixture = Join-Path $env:RUNNER_TEMP 'daemon-fixture'
Copy-Item -Recurse -LiteralPath (Join-Path $PSScriptRoot '../test/fixtures/windows-daemon') -Destination $fixture
Push-Location $fixture
try {
    $buildOutput = Invoke-Kolt build
    if ($buildOutput -notmatch 'starting native compiler daemon' -or $buildOutput -match 'falling back to subprocess') {
        throw 'The Windows build did not compile through the daemon'
    }
    if (!(Test-Path -LiteralPath 'build/debug/mingwX64/daemon-fixture.exe')) {
        throw 'The Windows executable is missing'
    }

    $testOutput = Invoke-Kolt test
    if ($testOutput -notmatch 'tests passed' -or $testOutput -match 'falling back to subprocess') {
        throw 'The Windows test did not compile through the daemon and run'
    }

    $staleDir = Join-Path $env:HOME '.kolt/daemon/stale/2.3.20'
    New-Item -ItemType Directory -Force -Path $staleDir | Out-Null
    [void](Invoke-Kolt daemon reap)
    if (Test-Path -LiteralPath $staleDir) { throw 'The reaper left a stale daemon directory' }
    if ((Invoke-Kolt daemon stop) -notmatch 'daemon stopped') { throw 'The reaper lost the live daemon' }

    $env:KOLT_NATIVE_DAEMON_JAR = "$daemon.missing"
    $fallbackOutput = Invoke-Kolt build --release
    if ($fallbackOutput -notmatch 'falling back to subprocess' -or
        !(Test-Path -LiteralPath 'build/release/mingwX64/daemon-fixture.exe')) {
        throw 'The Windows subprocess fallback did not build an executable'
    }
} finally {
    Get-ChildItem -LiteralPath "$env:HOME/.kolt/daemon" -Recurse -Filter '*.log' -ErrorAction SilentlyContinue |
        ForEach-Object { Get-Content -LiteralPath $_.FullName }
    Pop-Location
}
