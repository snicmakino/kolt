# Verify scripts/windows-deadline.ps1 cuts off a hung command and leaves the
# evidence #594 needs: whether the command was alive, a thread dump of each
# new java process, and the daemon logs. The hung command is a JVM sleeping
# in main, launched from a single-file source.
$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot '../scripts/windows-deadline.ps1')

$javaHome = @($env:JAVA_HOME_21_X64, $env:JAVA_HOME) | Where-Object { $_ } | Select-Object -First 1
$java = Join-Path $javaHome 'bin/java.exe'
$work = Join-Path ([IO.Path]::GetTempPath()) "deadline-test-$PID"
New-Item -ItemType Directory -Path $work | Out-Null
$failures = [Collections.Generic.List[string]]::new()

Set-Content -LiteralPath "$work/Hang.java" -Value @'
public class Hang {
    public static void main(String[] args) throws Exception {
        System.out.println("hanging");
        Thread.sleep(600_000);
    }
}
'@
$daemonLog = "$work/daemon/abc/2.3/jvm-compiler-daemon.log"
New-Item -ItemType Directory -Force -Path (Split-Path -Parent $daemonLog) | Out-Null
Set-Content -LiteralPath $daemonLog -Value 'daemon log line'

$message = $null
$elapsed = Measure-Command {
    try {
        Invoke-WithDeadline -Executable $java -Arguments @("$work/Hang.java") -LogPath "$work/hang.log" `
            -TimeoutSeconds 20 -DiagnosticsDirectory "$work/diag" -DaemonDirectory "$work/daemon" | Out-Null
    } catch {
        $message = $_.Exception.Message
    }
}
if (-not $message) { $failures.Add('hang: no error after the deadline') }
elseif ($message -notmatch 'still running') { $failures.Add("hang: message does not say the command was alive: $message") }
if ($elapsed.TotalSeconds -ge 120) { $failures.Add("hang: took $([int]$elapsed.TotalSeconds) s to cut off a 20 s deadline") }
$dumps = @(Get-ChildItem -LiteralPath "$work/diag" -Filter 'java-*-threads.txt' -ErrorAction SilentlyContinue)
if ($dumps.Count -ne 1) { $failures.Add("hang: expected one thread dump, found $($dumps.Count)") }
elseif (-not (Select-String -LiteralPath $dumps[0].FullName -Pattern 'Hang\.main' -Quiet)) {
    $failures.Add('hang: thread dump does not show the sleeping main thread')
}
if (-not (Test-Path -LiteralPath "$work/diag/daemon/abc/2.3/jvm-compiler-daemon.log")) { $failures.Add('hang: daemon log not copied') }
if (-not (Test-Path -LiteralPath "$work/diag/processes.txt")) { $failures.Add('hang: process list not written') }
$left = @(Get-CimInstance Win32_Process -Filter "Name = 'java.exe'" | Where-Object { $_.CommandLine -match 'Hang\.java' })
if ($left.Count -ne 0) {
    $failures.Add('hang: java still running after the deadline')
    $left | ForEach-Object { Stop-Process -Id $_.ProcessId -Force }
}

# A hung native grandchild holding the output pipe, like the native test
# executable under `kolt test`, must not outlive the deadline.
$message = $null
$elapsed = Measure-Command {
    try {
        Invoke-WithDeadline -Executable cmd.exe -Arguments @('/c', 'ping -n 517 127.0.0.1') `
            -LogPath "$work/child.log" -TimeoutSeconds 10 -DiagnosticsDirectory "$work/diag-child" | Out-Null
    } catch {
        $message = $_.Exception.Message
    }
}
if ($message -notmatch 'still running') { $failures.Add("child: unexpected result: $message") }
if ($elapsed.TotalSeconds -ge 90) { $failures.Add("child: took $([int]$elapsed.TotalSeconds) s to cut off a 10 s deadline") }
$pings = @(Get-CimInstance Win32_Process -Filter "Name = 'PING.EXE'" | Where-Object { $_.CommandLine -match '-n 517' })
if ($pings.Count -ne 0) {
    $failures.Add('child: grandchild still running after the deadline')
    $pings | ForEach-Object { Stop-Process -Id $_.ProcessId -Force }
}

# The command exits early but leaves a native child holding the output pipe.
$message = $null
$elapsed = Measure-Command {
    try {
        Invoke-WithDeadline -Executable cmd.exe -Arguments @('/c', 'start /b ping -n 518 127.0.0.1 & ping -n 4 127.0.0.1 >nul') `
            -LogPath "$work/orphan.log" -TimeoutSeconds 10 -DiagnosticsDirectory "$work/diag-orphan" | Out-Null
    } catch {
        $message = $_.Exception.Message
    }
}
if ($message -notmatch 'no longer running; descendants still running') { $failures.Add("orphan: unexpected result: $message") }
if ($elapsed.TotalSeconds -ge 90) { $failures.Add("orphan: took $([int]$elapsed.TotalSeconds) s to cut off a 10 s deadline") }
$pings = @(Get-CimInstance Win32_Process -Filter "Name = 'PING.EXE'" | Where-Object { $_.CommandLine -match '-n 518' })
if ($pings.Count -ne 0) {
    $failures.Add('orphan: child still running after the deadline')
    $pings | ForEach-Object { Stop-Process -Id $_.ProcessId -Force }
}

$output = Invoke-WithDeadline -Executable $java -Arguments @('-version') -LogPath "$work/version.log" `
    -TimeoutSeconds 120 -DiagnosticsDirectory "$work/diag-version"
if ($output -notmatch 'version') { $failures.Add('passing: output not returned') }
if (Test-Path -LiteralPath "$work/diag-version") { $failures.Add('passing: diagnostics written for a run within its deadline') }

$message = $null
try {
    Invoke-WithDeadline -Executable $java -Arguments @('-cp', $work, 'NoSuchClass') -LogPath "$work/fail.log" `
        -TimeoutSeconds 120 -DiagnosticsDirectory "$work/diag-fail" | Out-Null
} catch {
    $message = $_.Exception.Message
}
if ($message -notmatch 'failed with exit code 1') { $failures.Add("failing: unexpected result: $message") }

Remove-Item -LiteralPath $work -Recurse -Force -ErrorAction SilentlyContinue
if ($failures.Count -ne 0) {
    $failures | ForEach-Object { Write-Host "FAIL: $_" }
    exit 1
}
Write-Host 'windows_deadline_test: all checks passed'
# The failing case leaves $LASTEXITCODE at 1, and the pwsh step wrapper exits with it.
exit 0
