# Invoke-WithDeadline runs a native command, tees its output to a log and
# returns that output. When the deadline passes first (#594), a watchdog job
# records whether the command was still running, thread-dumps every java
# process started since -Since, copies the kolt daemon logs, and then kills
# those processes and the command's process tree so the step fails with
# evidence instead of hanging the job.
function Invoke-WithDeadline {
    param(
        [Parameter(Mandatory)][string]$Executable,
        [string[]]$Arguments = @(),
        [Parameter(Mandatory)][string]$LogPath,
        [Parameter(Mandatory)][int]$TimeoutSeconds,
        [Parameter(Mandatory)][string]$DiagnosticsDirectory,
        [string]$DaemonDirectory = '',
        [datetime]$Since = (Get-Date)
    )
    # Matched against Get-Process paths, which use backslashes.
    $executablePath = if ($Executable -match '[\\/]') {
        [IO.Path]::GetFullPath($Executable)
    } else {
        (Get-Command -Name $Executable -CommandType Application | Select-Object -First 1).Source
    }
    $marker = Join-Path $DiagnosticsDirectory 'deadline.txt'
    $stepStart = Get-Date
    $watchdog = Start-Job -ArgumentList $marker, $DiagnosticsDirectory, $executablePath, $stepStart.Ticks,
        $Since.Ticks, $TimeoutSeconds, $DaemonDirectory -ScriptBlock {
        param($marker, $directory, $executablePath, $stepTicks, $sinceTicks, $timeoutSeconds, $daemonDirectory)
        $stepStart = [datetime]::new($stepTicks)
        $since = [datetime]::new($sinceTicks)
        $deadline = $stepStart.AddSeconds($timeoutSeconds)

        # Sample the command's process tree until the deadline. A descendant
        # can outlive the command and still hold the output pipe, so the tree
        # cannot be rebuilt from the command at the deadline. Creation times
        # guard against reused pids. A command that exits before the first
        # sample is not tracked; kolt.exe waits for its non-daemon children,
        # and its detached daemons are java, which the java sweep below kills.
        $tracked = @{}
        do {
            $all = @(Get-CimInstance Win32_Process)
            foreach ($p in $all) {
                if ($p.ExecutablePath -eq $executablePath -and $p.CreationDate -ge $stepStart) {
                    $tracked[$p.ProcessId] = $p.CreationDate
                }
            }
            do {
                $added = $false
                foreach ($p in $all) {
                    if (-not $tracked.ContainsKey($p.ProcessId) -and $tracked.ContainsKey($p.ParentProcessId) -and
                        $p.CreationDate -ge $tracked[$p.ParentProcessId]) {
                        $tracked[$p.ProcessId] = $p.CreationDate
                        $added = $true
                    }
                }
            } while ($added)
            Start-Sleep -Seconds 1
        } while ((Get-Date) -lt $deadline)

        New-Item -ItemType Directory -Force -Path $directory | Out-Null
        $all = @(Get-CimInstance Win32_Process)
        $alive = @($all | Where-Object { $tracked.ContainsKey($_.ProcessId) -and $tracked[$_.ProcessId] -eq $_.CreationDate })
        $command = @($alive | Where-Object { $_.ExecutablePath -eq $executablePath })
        $status = if ($command) { "still running (pid $($command.ProcessId -join ', '))" } else { 'no longer running' }
        $others = @($alive | Where-Object { $_.ExecutablePath -ne $executablePath })
        if ($others) { $status += "; descendants still running: pid $($others.ProcessId -join ', ')" }
        Set-Content -LiteralPath $marker -Value "deadline of $timeoutSeconds s reached; the command was $status"

        $all | Select-Object ProcessId, ParentProcessId, Name, CommandLine |
            Format-List | Out-String -Width 4096 | Set-Content -LiteralPath (Join-Path $directory 'processes.txt')
        $javas = @(Get-Process -Name java -ErrorAction SilentlyContinue | Where-Object { $_.StartTime -ge $since })
        foreach ($java in $javas) {
            $jcmd = Join-Path (Split-Path -Parent $java.Path) 'jcmd.exe'
            $dump = Join-Path $directory "java-$($java.Id)-threads.txt"
            if (-not (Test-Path -LiteralPath $jcmd)) {
                Set-Content -LiteralPath $dump -Value "no jcmd next to $($java.Path)"
                continue
            }
            $jcmdProcess = Start-Process -FilePath $jcmd -ArgumentList "$($java.Id) Thread.print -l" -NoNewWindow `
                -PassThru -RedirectStandardOutput $dump -RedirectStandardError "$dump.stderr"
            if (-not $jcmdProcess.WaitForExit(60000)) { $jcmdProcess.Kill() }
        }
        if ($daemonDirectory -and (Test-Path -LiteralPath $daemonDirectory)) {
            $root = (Resolve-Path -LiteralPath $daemonDirectory).Path
            foreach ($log in Get-ChildItem -LiteralPath $root -Recurse -File -Filter '*.log') {
                $target = Join-Path (Join-Path $directory 'daemon') $log.FullName.Substring($root.Length)
                New-Item -ItemType Directory -Force -Path (Split-Path -Parent $target) | Out-Null
                Copy-Item -LiteralPath $log.FullName -Destination $target
            }
        }
        # Any tracked process left would keep the output pipe open and block
        # the step; taskkill /T also catches children born since the last sample.
        foreach ($process in $command) { & taskkill.exe /T /F /PID $process.ProcessId 2>&1 | Out-Null }
        $alive | ForEach-Object { Stop-Process -Id $_.ProcessId -Force -ErrorAction SilentlyContinue }
        $javas | Stop-Process -Force -ErrorAction SilentlyContinue
    }

    $exitCode = $null
    try {
        # Windows PowerShell turns redirected stderr lines into errors; keep
        # them as output like pwsh does.
        $ErrorActionPreference = 'Continue'
        & $executablePath @Arguments 2>&1 | ForEach-Object { "$_" } | Tee-Object -FilePath $LogPath | Out-Host
        $exitCode = $LASTEXITCODE
    } finally {
        if (Test-Path -LiteralPath $marker) { Wait-Job -Job $watchdog -Timeout 600 | Out-Null }
        Stop-Job -Job $watchdog
        Remove-Job -Job $watchdog -Force
    }
    $name = Split-Path -Leaf $executablePath
    if (Test-Path -LiteralPath $marker) {
        throw "$name ${Arguments}: $((Get-Content -LiteralPath $marker -Raw).Trim()) (diagnostics in $DiagnosticsDirectory)"
    }
    if ($exitCode -ne 0) { throw "$name $Arguments failed with exit code $exitCode" }
    Get-Content -LiteralPath $LogPath -Raw
}
