# Shared channel identity for control/selector/UI bridges (stable/beta/rc).
# Every layer must agree: root leaf, release-channel.json, deployment
# manifest, JAR hash, embedded build.info, and the pid marker. Any mismatch
# throws before a request file is written.
$script:HsChannelTable = [ordered]@{
    stable = @{ RuntimeDirectoryName = 'Hearthstone Script'; DiagnosticDirectory = 'Stable'; WindowTitle = 'hs-script' }
    beta = @{ RuntimeDirectoryName = 'Hearthstone Script Beta'; DiagnosticDirectory = 'Beta'; WindowTitle = 'hs-script-beta' }
    'release-candidate' = @{ RuntimeDirectoryName = 'Hearthstone Script Release Candidate'; DiagnosticDirectory = 'ReleaseCandidate'; WindowTitle = 'hs-script-release-candidate' }
}

function Resolve-HsChannel([string]$Channel) {
    $c = ([string]$Channel).Trim().ToLowerInvariant()
    if ($c -in @('rc', 'releasecandidate', 'release_candidate')) { $c = 'release-candidate' }
    if (-not $script:HsChannelTable.Contains($c)) { throw "Unsupported channel: $Channel (expected stable|beta|release-candidate)" }
    return $c
}

function Get-HsChannelInfo([string]$Channel) {
    $c = Resolve-HsChannel $Channel
    $row = $script:HsChannelTable[$c]
    [pscustomobject]@{ Channel = $c; RuntimeDirectoryName = $row.RuntimeDirectoryName; DiagnosticDirectory = $row.DiagnosticDirectory; WindowTitle = $row.WindowTitle }
}

function Get-HsRuntimeKey([string]$RuntimeRoot) {
    $canonical = [System.IO.Path]::GetFullPath($RuntimeRoot).TrimEnd('\').ToLowerInvariant()
    $sha = [System.Security.Cryptography.SHA256]::Create()
    try { $hash = $sha.ComputeHash([System.Text.Encoding]::UTF8.GetBytes($canonical)) }
    finally { $sha.Dispose() }
    return (([System.BitConverter]::ToString($hash) -replace '-', '').Substring(0, 24))
}

function Assert-HsChannelIdentity {
    param(
        [Parameter(Mandatory)][string]$Channel,
        [Parameter(Mandatory)][string]$RuntimeRoot,
        [string]$DeploymentId = ''
    )
    $info = Get-HsChannelInfo $Channel
    $root = [System.IO.Path]::GetFullPath($RuntimeRoot).TrimEnd('\')
    if ((Split-Path -Leaf $root) -cne $info.RuntimeDirectoryName) {
        throw "channel-root-mismatch: channel=$($info.Channel) root leaf=$(Split-Path -Leaf $root) expected=$($info.RuntimeDirectoryName)"
    }
    $channelPath = Join-Path $root 'release-channel.json'
    if (-not (Test-Path -LiteralPath $channelPath -PathType Leaf)) { throw "release-channel.json missing: $channelPath" }
    $channelConfig = Get-Content -LiteralPath $channelPath -Raw | ConvertFrom-Json
    if ((Resolve-HsChannel ([string]$channelConfig.channel)) -cne $info.Channel -or
        [string]$channelConfig.runtimeDirectoryName -cne $info.RuntimeDirectoryName) {
        throw "channel-config-mismatch: release-channel.json does not declare $($info.Channel)/$($info.RuntimeDirectoryName)"
    }
    $manifestPath = Join-Path $root 'deployment-manifest.json'
    if (-not (Test-Path -LiteralPath $manifestPath -PathType Leaf)) { throw "Deployment manifest missing: $manifestPath" }
    $manifest = Get-Content -LiteralPath $manifestPath -Raw | ConvertFrom-Json
    if ([string]$manifest.releaseChannel -cne $info.Channel -or
        [string]$manifest.runtimeDirectoryName -cne $info.RuntimeDirectoryName -or
        [string]::IsNullOrWhiteSpace([string]$manifest.deploymentId)) {
        throw "channel-manifest-mismatch: manifest does not declare $($info.Channel)/$($info.RuntimeDirectoryName)"
    }
    if (-not [string]::IsNullOrWhiteSpace($DeploymentId) -and [string]$manifest.deploymentId -cne $DeploymentId) {
        throw 'channel-deployment-mismatch: -DeploymentId does not match manifest'
    }
    $jarName = [string]$manifest.appJar
    if ([System.IO.Path]::GetFileName($jarName) -cne $jarName) { throw 'Manifest appJar must name a single JAR in the runtime root.' }
    $jarPath = Join-Path $root $jarName
    if (-not (Test-Path -LiteralPath $jarPath -PathType Leaf)) { throw "Manifest-selected JAR missing: $jarPath" }
    $jarHash = (Get-FileHash -LiteralPath $jarPath -Algorithm SHA256).Hash.ToLowerInvariant()
    if ($jarHash -cne ([string]$manifest.appJarSha256).ToLowerInvariant()) { throw 'manifest-app-hash-mismatch' }
    Add-Type -AssemblyName System.IO.Compression.FileSystem -ErrorAction SilentlyContinue
    $zip = [System.IO.Compression.ZipFile]::OpenRead($jarPath)
    try {
        $entry = $zip.GetEntry('build.info'); if ($null -eq $entry) { throw 'Embedded build.info missing.' }
        $reader = [System.IO.StreamReader]::new($entry.Open())
        try { $build = @{}; foreach ($line in ($reader.ReadToEnd() -split "`r?`n")) { if ($line -match '^([^=]+)=(.*)$') { $build[$Matches[1]] = $Matches[2] } } }
        finally { $reader.Dispose() }
    } finally { $zip.Dispose() }
    if ([string]$build.channel -cne $info.Channel -or
        [string]::IsNullOrWhiteSpace([string]$build.version) -or
        [string]::IsNullOrWhiteSpace([string]$build.artifactId) -or
        [string]$build.buildTimestampPacific -cne [string]$manifest.buildTimestampPacific) {
        throw 'channel-buildinfo-mismatch: embedded build.info does not match manifest/channel'
    }
    [pscustomobject]@{
        Channel = $info.Channel; RuntimeRoot = $root; RuntimeDirectoryName = $info.RuntimeDirectoryName
        DiagnosticDirectory = $info.DiagnosticDirectory; WindowTitle = $info.WindowTitle
        RuntimeKey = Get-HsRuntimeKey $root; Manifest = $manifest; BuildInfo = $build
        JarPath = $jarPath; JarHash = $jarHash; DeploymentId = [string]$manifest.deploymentId
    }
}

function Assert-HsPidMarker {
    # Returns marker PID. If -ProcessId given it must equal the marker PID;
    # the live process must be java/javaw with matching start time (+-1s)
    # and executable path when the marker records them.
    param(
        [Parameter(Mandatory)]$Identity,
        [int]$ProcessId = 0
    )
    $markerPath = Join-Path $Identity.RuntimeRoot 'hs-script.pid.json'
    if (-not (Test-Path -LiteralPath $markerPath -PathType Leaf)) { throw "pid-marker-missing: $markerPath" }
    $rawMarker = Get-Content -LiteralPath $markerPath -Raw
    $marker = $rawMarker | ConvertFrom-Json
    # ConvertFrom-Json coerces ISO dates to DateTime and [string] loses
    # precision/zone; read the exact recorded start time from raw text
    # (same approach as deployment-contract.ps1).
    $startMatch = [regex]::Match($rawMarker, '"processStartTimeUtc"\s*:\s*"(?<value>[^"]+)"')
    $markerStartText = if ($startMatch.Success) { $startMatch.Groups['value'].Value } else { '' }
    $markerPid = 0
    if (-not [int]::TryParse([string]$marker.processId, [ref]$markerPid) -or $markerPid -le 0) { throw 'pid-marker-invalid: processId' }
    if ((Resolve-HsChannel ([string]$marker.releaseChannel)) -cne $Identity.Channel -or
        [string]$marker.runtimeDirectoryName -cne $Identity.RuntimeDirectoryName -or
        [System.IO.Path]::GetFullPath([string]$marker.runtimeRoot).TrimEnd('\') -ine $Identity.RuntimeRoot) {
        throw 'pid-marker-channel-mismatch'
    }
    if (-not [string]::IsNullOrWhiteSpace([string]$marker.deploymentId) -and
        [string]$marker.deploymentId -cne $Identity.DeploymentId) { throw 'pid-marker-deployment-mismatch' }
    if ($ProcessId -gt 0 -and $ProcessId -ne $markerPid) {
        throw "pid-marker-mismatch: requested PID $ProcessId is not the $($Identity.Channel) marker PID $markerPid"
    }
    $process = Get-CimInstance Win32_Process -Filter "ProcessId = $markerPid" -ErrorAction SilentlyContinue
    if ($null -eq $process -or [string]$process.Name -notin @('java.exe', 'javaw.exe')) {
        throw "pid-marker-stale: marker PID $markerPid is not a live Java process"
    }
    if (-not [string]::IsNullOrWhiteSpace($markerStartText)) {
        $markerStart = [DateTimeOffset]::Parse($markerStartText).ToUniversalTime()
        $liveStart = (Get-Process -Id $markerPid -ErrorAction Stop).StartTime.ToUniversalTime()
        if ([Math]::Abs(($markerStart - $liveStart).TotalMilliseconds) -gt 1000) { throw 'pid-marker-stale: start time mismatch (PID reused?)' }
    }
    if (-not [string]::IsNullOrWhiteSpace([string]$marker.executablePath) -and
        -not [string]::IsNullOrWhiteSpace([string]$process.ExecutablePath) -and
        [System.IO.Path]::GetFullPath([string]$marker.executablePath) -ine [System.IO.Path]::GetFullPath([string]$process.ExecutablePath)) {
        throw 'pid-marker-stale: executable path mismatch'
    }
    return $markerPid
}

Export-ModuleMember -Function Resolve-HsChannel, Get-HsChannelInfo, Get-HsRuntimeKey, Assert-HsChannelIdentity, Assert-HsPidMarker
