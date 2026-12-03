param([string]$Case = '*')

$ErrorActionPreference = 'Stop'
Import-Module Microsoft.PowerShell.Utility
$config = Get-Content -Raw -LiteralPath (Join-Path $PSScriptRoot '../kolt.toml')
$version = [regex]::Match($config, '(?m)^\[kotlin\]\r?\nversion = "([^"]+)"').Groups[1].Value
$oldName = "kotlin-native-prebuilt-windows-x86_64-$version.zip"
$newName = "kotlin-native-prebuilt-$version-windows-x86_64.zip"
$oldUrl = "https://github.com/JetBrains/kotlin/releases/download/v$version/$oldName"
$newUrl = "https://github.com/JetBrains/kotlin/releases/download/v$version/$newName"
$apiUrl = "https://api.github.com/repos/JetBrains/kotlin/releases/tags/v$version"
$bytes = [System.Text.Encoding]::UTF8.GetBytes('compiler archive')
$hash = [Convert]::ToHexString([System.Security.Cryptography.SHA256]::HashData($bytes)).ToLowerInvariant()
$requests = [System.Collections.Generic.List[string]]::new()
$operations = [System.Collections.Generic.List[string]]::new()
$responses = @{ $newUrl = $bytes }
$httpFailures = @{}
$metadata = @{ assets = @(@{ name = $newName; digest = "sha256:$hash" }) }
$roots = @('different-upstream-layout')

function Assert-Equal($Expected, $Actual) {
    if (($Expected | ConvertTo-Json -Compress) -cne ($Actual | ConvertTo-Json -Compress)) {
        throw "Expected '$Expected', got '$Actual'"
    }
}

function Throw-Http([int]$Status) {
    $response = [System.Net.Http.HttpResponseMessage]::new([System.Net.HttpStatusCode]$Status)
    throw [Microsoft.PowerShell.Commands.HttpResponseException]::new("HTTP $Status", $response)
}

function Invoke-WebRequest($Uri, $OutFile, $Headers) {
    $requests.Add($Uri)
    if ($httpFailures.ContainsKey($Uri)) { Throw-Http $httpFailures[$Uri] }
    if ($Uri -eq $transportFailureUri) { throw $transportFailure }
    if (!$responses.ContainsKey($Uri)) { Throw-Http 404 }
    [System.IO.File]::WriteAllBytes($OutFile, $responses[$Uri])
}

function Invoke-RestMethod($Uri, $Headers) {
    $requests.Add($Uri)
    if ($httpFailures.ContainsKey($Uri)) { Throw-Http $httpFailures[$Uri] }
    if ($Uri -eq $transportFailureUri) { throw $transportFailure }
    if ($Uri -eq $apiUrl) {
        if (!$Headers['User-Agent']) { throw 'Missing User-Agent' }
        return $metadata
    }
    if ($Uri -eq "$oldUrl.sha256") { return $oldChecksum }
    Throw-Http 404
}

function tar.exe {
    $operations.Add('extract')
    $destination = $args[[Array]::IndexOf($args, '-C') + 1]
    foreach ($root in $roots) {
        $bin = Join-Path $destination "$root/bin"
        New-Item -ItemType Directory -Path $bin | Out-Null
        if ($includeBinary) { Set-Content -LiteralPath (Join-Path $bin 'konanc') -Value 'compiler' }
    }
    $global:LASTEXITCODE = 0
}

function Test-Setup([string]$Name, [scriptblock]$Body) {
    if ($Name -notlike $Case) { return }
    $requests.Clear()
    $operations.Clear()
    $responses.Clear()
    $httpFailures.Clear()
    $script:transportFailureUri = ''
    $script:transportFailure = ''
    $responses[$newUrl] = $bytes
    $script:metadata = @{ assets = @(@{ name = $newName; digest = "sha256:$hash" }) }
    $script:roots = @('different-upstream-layout')
    $script:includeBinary = $true
    $script:oldChecksum = $hash
    $install = Join-Path ([System.IO.Path]::GetTempPath()) "kolt-konanc-test-$([guid]::NewGuid().ToString('N'))"
    New-Item -ItemType Directory -Path $install | Out-Null
    try {
        & $Body $install
        Write-Host "PASS: $Name"
    } finally {
        Remove-Item -Recurse -Force -LiteralPath $install
    }
}

function Assert-Rejected($Install, [string]$Message, $ExpectedOperations = @()) {
    $failure = $null
    try { & "$PSScriptRoot/setup-windows-konanc.ps1" -InstallDirectory $Install | Out-Null }
    catch { $failure = $_.Exception.Message }
    if (!$failure -or $failure -notmatch $Message) { throw "Expected error matching '$Message', got '$failure'" }
    Assert-Equal $ExpectedOperations $operations.ToArray()
    Assert-Equal 0 @(Get-ChildItem -Force -LiteralPath $Install).Count
}

Test-Setup 'old-name 404 installs the verified new archive and returns home and version' {
    param($install)
    $stale = Join-Path $install 'previous-extraction/bin'
    New-Item -ItemType Directory -Path $stale | Out-Null
    Set-Content -LiteralPath (Join-Path $stale 'konanc') -Value 'stale compiler'
    $result = & "$PSScriptRoot/setup-windows-konanc.ps1" -InstallDirectory $install
    Assert-Equal @($oldUrl, $newUrl, $apiUrl) $requests.ToArray()
    Assert-Equal $version $result.Version
    Assert-Equal $true (Test-Path -LiteralPath (Join-Path $result.Home 'bin/konanc'))
    Assert-Equal @('extract') $operations.ToArray()
    Assert-Equal 'compiler' (Get-Content -LiteralPath (Join-Path $result.Home 'bin/konanc'))
    Assert-Equal 'stale compiler' (Get-Content -LiteralPath (Join-Path $stale 'konanc'))
}

Test-Setup 'published old archive uses its own checksum without the API' {
    param($install)
    $oldBytes = [System.Text.Encoding]::UTF8.GetBytes('different legacy archive bytes')
    $responses[$oldUrl] = $oldBytes
    $script:oldChecksum = [Convert]::ToHexString([System.Security.Cryptography.SHA256]::HashData($oldBytes))
    $result = & "$PSScriptRoot/setup-windows-konanc.ps1" -InstallDirectory $install
    Assert-Equal @($oldUrl, "$oldUrl.sha256") $requests.ToArray()
    Assert-Equal $true (Test-Path -LiteralPath (Join-Path $result.Home 'bin/konanc'))
}

Test-Setup 'archive failures other than 404 do not switch names' {
    param($install)
    foreach ($url in @($oldUrl, $newUrl)) {
        foreach ($failure in @('403', '429', '500', 'network', 'write')) {
            $requests.Clear()
            $httpFailures.Clear()
            $script:transportFailureUri = ''
            if ($failure -in @('network', 'write')) {
                $script:transportFailureUri = $url
                $script:transportFailure = "$failure failed"
            } else { $httpFailures[$url] = [int]$failure }
            Assert-Rejected $install $failure
            $expected = if ($url -eq $oldUrl) { @($oldUrl) } else { @($oldUrl, $newUrl) }
            Assert-Equal $expected $requests.ToArray()
        }
    }
}

Test-Setup 'API metadata requires one exact asset with a SHA256 digest' {
    param($install)
    $asset = @{ name = $newName; digest = "sha256:$hash" }
    $invalid = @(
        @{ assets = @($asset, $asset) },
        @{ assets = @() },
        @{ assets = @(@{ name = 'other'; digest = "sha256:$hash" }) },
        @{ assets = @(@{ name = $newName; digest = $null }) },
        @{ assets = @(@{ name = $newName; digest = "sha1:$hash" }) },
        @{ assets = @(@{ name = $newName; digest = 'sha256:abc' }) },
        @{ assets = @(@{ name = $newName; digest = "sha256:$('g' * 64)" }) }
    )
    foreach ($value in $invalid) {
        $requests.Clear()
        $script:metadata = $value
        Assert-Rejected $install 'valid SHA256 digest'
        Assert-Equal @($oldUrl, $newUrl, $apiUrl) $requests.ToArray()
    }
}

Test-Setup 'API rate limits are diagnosed without extracting or falling back' {
    param($install)
    foreach ($status in @(403, 429)) {
        $requests.Clear()
        $httpFailures[$apiUrl] = $status
        Assert-Rejected $install "HTTP $status;.*rate limit"
        Assert-Equal @($oldUrl, $newUrl, $apiUrl) $requests.ToArray()
    }
}

Test-Setup 'verification failures never extract or change checksum sources' {
    param($install)
    foreach ($failure in @('old-checksum-404', 'old-mismatch', 'new-mismatch', 'api-500', 'api-network')) {
        $requests.Clear()
        $httpFailures.Clear()
        $responses.Remove($oldUrl)
        $responses[$newUrl] = $bytes
        $script:oldChecksum = $hash
        $expectedMessage = 'SHA256 mismatch'
        switch ($failure) {
            'old-checksum-404' {
                $responses[$oldUrl] = $bytes
                $httpFailures["$oldUrl.sha256"] = 404
                $expectedMessage = 'HTTP 404'
            }
            'old-mismatch' { $responses[$oldUrl] = $bytes; $script:oldChecksum = '0' * 64 }
            'new-mismatch' { $responses[$newUrl] = [System.Text.Encoding]::UTF8.GetBytes('tampered') }
            'api-500' { $httpFailures[$apiUrl] = 500; $expectedMessage = 'HTTP 500' }
            'api-network' {
                $script:transportFailureUri = $apiUrl
                $script:transportFailure = 'network offline'
                $expectedMessage = 'network offline'
            }
        }
        Assert-Rejected $install $expectedMessage
        $expected = if ($failure.StartsWith('old-')) { @($oldUrl, "$oldUrl.sha256") }
            else { @($oldUrl, $newUrl, $apiUrl) }
        Assert-Equal $expected $requests.ToArray()
    }
}

Test-Setup 'zero or multiple extracted directories are rejected before installation' {
    param($install)
    foreach ($count in @(2, 0)) {
        $operations.Clear()
        $script:roots = if ($count -eq 2) { @('first', 'second') } else { @() }
        Assert-Rejected $install 'exactly one top-level directory' @('extract')
    }
}

Test-Setup 'missing compiler is rejected before publishing the directory' {
    param($install)
    $script:includeBinary = $false
    Assert-Rejected $install 'konanc binary not found' @('extract')
}

Test-Setup 'missing both archives reports both candidate names' {
    param($install)
    $responses.Remove($newUrl)
    Assert-Rejected $install "$([regex]::Escape($oldName)).*$([regex]::Escape($newName))"
    Assert-Equal @($oldUrl, $newUrl) $requests.ToArray()
}
