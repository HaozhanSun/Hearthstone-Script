[CmdletBinding()]
param(
    [ValidateSet('stable', 'beta', 'release-candidate')]
    [string]$Channel,
    [string]$RuntimeRoot = (Split-Path -Parent $MyInvocation.MyCommand.Path),
    [string]$SharedGameLogRoot = 'D:\Hearthstone\Logs',
    [string]$DiagnosticArchiveRoot = 'D:\HearthstoneScriptArchives',
    [string]$LegacyDiagnosticsRoot = 'D:\Workspace\HearthstoneDiagnostics',
    [string]$ScriptTempRoot = 'D:\HearthstoneScriptTemp',
    [string]$WorktreesRoot = 'D:\Workspace\CodexWorktrees',
    [switch]$StorageDryRun,
    [string]$TaskNameOverride = '',
    [datetime]$NowUtc = [datetime]::UtcNow,
    [int]$MaxDeletes = 25000,
    [string]$TestOnlyDisappearBeforeDeletePath = '',
    [string]$TestOnlyDisappearParentBeforeMetadataPath = '',
    [switch]$InstallTask,
    [switch]$VerifyTask,
    [switch]$DescribeTask
)

$ErrorActionPreference = 'Stop'
$RetentionDays = 30
$TaskPrefix = 'HearthstoneScript.DiagnosticRetention.'
$SupportedExtensions = @('.log', '.jsonl', '.png', '.jpg', '.jpeg', '.webp', '.txt', '.state', '.json', '.csv', '.tsv', '.err')
$RuntimeDiagnosticDirectories = @(
    'app', 'debug-screenshots', 'decision-trace', 'e2e-evidence', 'game-results',
    'mcts-deck-profile', 'mcts-replay', 'mulligan', 'offline-rank-two-roi',
    'rank-ocr-preprocess', 'unknown-cards', 'unknown-states'
)
$ArtifactCategories = @($RuntimeDiagnosticDirectories | Where-Object { $_ -ne 'app' })
$ArchiveBatchPattern = '^C-volume-reclaim-[0-9]{8}-[0-9]{6}$'
# Storage policy (2026-12-19): every script-owned class is count/age/size
# capped. Pins: current deployment + newest items below. Unparseable
# versions, reparse points, and implausible timestamps fail closed.
$KeepRuntimeZips = 5          # current manifest version + 4 newest others
$KeepRollbackDirs = 2         # per channel prefix, by manifest generatedAt
$KeepPortableDirs = 2         # newest portable-transfer versions
$KeepReleaseVersions = 5      # complete zip+jar version sets
$StageRetentionDays = 14      # promotion stage + script temp
$ArtifactSizeCapBytes = 40GB  # live hash categories, oldest-first >14d
$StorageRunByteCap = 250GB    # circuit breaker vs policy bug

function Get-CanonicalPath([string]$Path) {
    return [System.IO.Path]::GetFullPath($Path).TrimEnd('\')
}

function Get-RuntimeKey([string]$Path) {
    $sha = [System.Security.Cryptography.SHA256]::Create()
    try {
        $hash = $sha.ComputeHash([System.Text.Encoding]::UTF8.GetBytes((Get-CanonicalPath $Path).ToLowerInvariant()))
        return (([System.BitConverter]::ToString($hash) -replace '-', '').Substring(0, 24))
    } finally { $sha.Dispose() }
}

function Assert-DeploymentIdentity([string]$Root, [string]$ExpectedChannel) {
    $manifestPath = Join-Path $Root 'deployment-manifest.json'
    if (-not (Test-Path -LiteralPath $manifestPath -PathType Leaf)) { throw "Deployment manifest missing: $manifestPath" }
    $manifest = Get-Content -LiteralPath $manifestPath -Raw | ConvertFrom-Json
    $runtimeNames = @{
        stable = 'Hearthstone Script'
        beta = 'Hearthstone Script Beta'
        'release-candidate' = 'Hearthstone Script Release Candidate'
    }
    if ([string]$manifest.releaseChannel -cne $ExpectedChannel -or
        [string]$manifest.runtimeDirectoryName -cne $runtimeNames[$ExpectedChannel] -or
        (Split-Path -Leaf $Root) -cne $runtimeNames[$ExpectedChannel]) {
        throw "Runtime identity mismatch; refusing diagnostic cleanup: root=$Root channel=$ExpectedChannel"
    }
}

function Test-ReparsePath([string]$Path) {
    $root = [System.IO.Path]::GetPathRoot($Path)
    $current = $root
    $relative = $Path.Substring($root.Length).TrimStart('\')
    foreach ($part in ($relative -split '[\\/]')) {
        if ([string]::IsNullOrWhiteSpace($part)) { continue }
        $current = Join-Path $current $part
        if (-not (Test-Path -LiteralPath $current)) { return $false }
        $attributes = [System.IO.File]::GetAttributes($current)
        if (($attributes -band [System.IO.FileAttributes]::ReparsePoint) -ne 0) { return $true }
    }
    return $false
}

function Test-AllowedDiagnostic([string]$Path, [string]$Root, [string]$Scope) {
    $prefix = $Root.TrimEnd('\') + '\'
    if (-not $Path.StartsWith($prefix, [System.StringComparison]::OrdinalIgnoreCase)) { return $false }
    $relative = $Path.Substring($prefix.Length)
    $parts = $relative -split '[\\/]'
    if ($parts.Count -lt 1) { return $false }
    $extension = [System.IO.Path]::GetExtension($Path).ToLowerInvariant()
    if ($extension -notin $SupportedExtensions) { return $false }
    $name = [System.IO.Path]::GetFileName($Path).ToLowerInvariant()
    if ($name -in @('config.json', 'settings.json', 'user-data.json', 'statistics.db', 'deployment-manifest.json') -or
        $name.EndsWith('.rollback') -or $name.Contains('rollback-backup')) { return $false }
    switch ($Scope) {
        'runtime' { return ($parts.Count -eq 1 -or $parts[0].ToLowerInvariant() -in $RuntimeDiagnosticDirectories) }
        'evidence' { return $true }
        'ocr' { return $extension -eq '.png' }
        'debug-mouse' { return $extension -in @('.csv', '.png') }
        'external-log' {
            if ($parts.Count -eq 1) { return $extension -eq '.log' }
            return ($parts.Count -eq 2 -and $parts[0] -ieq 'app' -and $extension -eq '.log')
        }
        'artifact' { return $true }
        'desktop-capture' { return ($parts.Count -eq 1 -and $name -match '^(desktop|beta-window)-[0-9]{8}-[0-9]{6}\.png$') }
        'legacy-diagnostics' { return ($extension -in @('.png', '.jpg', '.jpeg', '.webp', '.log', '.jsonl', '.err')) }
        'archive-artifact' { return $true }
        'shared-game-log' { return $extension -eq '.log' }
        default { return $false }
    }
}

function Test-ActiveFile([string]$Path, [string[]]$ActivePaths) {
    $full = (Get-CanonicalPath $Path)
    foreach ($activePath in $ActivePaths) {
        if ($full -ieq (Get-CanonicalPath $activePath)) { return $true }
    }
    return $false
}

function Get-DiagnosticArchiveRoots([string]$ArchiveRoot, [string]$ExpectedChannel) {
    if ([string]::IsNullOrWhiteSpace($ArchiveRoot)) { return @() }
    $channelDirectory = switch ($ExpectedChannel) {
        'stable' { 'Stable' }
        'beta' { 'Beta' }
        'release-candidate' { 'ReleaseCandidate' }
        default { return @() }
    }
    $normalizedRoot = Get-CanonicalPath $ArchiveRoot
    if (-not (Test-Path -LiteralPath $normalizedRoot -PathType Container) -or (Test-ReparsePath $normalizedRoot)) { return @() }
    try { $batches = [System.IO.Directory]::EnumerateDirectories($normalizedRoot) } catch { return @() }
    $roots = [System.Collections.Generic.List[object]]::new()
    foreach ($batch in $batches) {
        if ([System.IO.Path]::GetFileName($batch) -notmatch $ArchiveBatchPattern -or (Test-ReparsePath $batch)) { continue }
        $channelRoot = Join-Path $batch $channelDirectory
        if (-not (Test-Path -LiteralPath $channelRoot -PathType Container) -or (Test-ReparsePath $channelRoot)) { continue }
        foreach ($category in $ArtifactCategories) {
            $categoryRoot = Join-Path $channelRoot $category
            if ((Test-Path -LiteralPath $categoryRoot -PathType Container) -and (-not (Test-ReparsePath $categoryRoot))) {
                $roots.Add([pscustomobject]@{ Name = "archive-$ExpectedChannel-$category"; Path = $categoryRoot; Scope = 'archive-artifact' })
            }
        }
    }
    return @($roots)
}

function Test-ExclusiveOpen([string]$Path) {
    $stream = $null
    try {
        $stream = [System.IO.File]::Open($Path, [System.IO.FileMode]::Open, [System.IO.FileAccess]::Read, [System.IO.FileShare]::None)
        return [pscustomobject]@{ Opened = $true; Exception = $null }
    } catch {
        $exception = $_.Exception
        if ($exception -is [System.Management.Automation.MethodInvocationException] -and $null -ne $exception.InnerException) { $exception = $exception.InnerException }
        return [pscustomobject]@{ Opened = $false; Exception = $exception }
    } finally {
        if ($null -ne $stream) { $stream.Dispose() }
    }
}

function Get-ErrorKey([string]$RootName, [string]$Stage, [System.Exception]$Exception) {
    $hresult = '0x{0:X8}' -f ($Exception.HResult -band 0xffffffffL)
    return "$RootName|$Stage|$($Exception.GetType().FullName)|$hresult"
}

function Get-UnderlyingException([System.Exception]$Exception) {
    while ($Exception -is [System.Management.Automation.MethodInvocationException] -and $null -ne $Exception.InnerException) { $Exception = $Exception.InnerException }
    return $Exception
}

function Test-EnumeratedPathDisappeared([string]$Path) {
    if (-not (Test-Path -LiteralPath $Path)) { return $true }
    $parent = [System.IO.Path]::GetDirectoryName($Path)
    return (-not [string]::IsNullOrWhiteSpace($parent) -and -not (Test-Path -LiteralPath $parent -PathType Container))
}

function Write-DurableSummary([string]$Path, [string]$Line) {
    $directory = Split-Path -Parent $Path
    if (Test-ReparsePath $directory) { throw "Diagnostic summary directory is a reparse point: $directory" }
    if ((Test-Path -LiteralPath $Path) -and (Test-ReparsePath $Path)) { throw "Diagnostic summary file is a reparse point: $Path" }
    New-Item -ItemType Directory -Path $directory -Force | Out-Null
    $normalized = ($Line -replace '[\r\n]+', ' ').Trim()
    if ($normalized.Length -gt 2048) { $normalized = $normalized.Substring(0, 2048) }
    if ((Test-Path -LiteralPath $Path -PathType Leaf) -and (Get-Item -LiteralPath $Path).Length -ge 262144) {
        $tail = @(Get-Content -LiteralPath $Path -Tail 100 -ErrorAction Stop)
        [System.IO.File]::WriteAllLines($Path, [string[]]$tail, [System.Text.UTF8Encoding]::new($false))
    }
    [System.IO.File]::AppendAllText($Path, $normalized + [Environment]::NewLine, [System.Text.UTF8Encoding]::new($false))
}

function Invoke-DiagnosticRetention([string]$ExpectedChannel, [string]$Root, [datetime]$Now, [int]$Limit, [string]$SharedRoot, [string]$ArchiveRoot, [string]$TestOnlyDisappearPath, [string]$TestOnlyDisappearParentPath, [string]$LegacyRoot = '') {
    $Root = Get-CanonicalPath $Root
    Assert-DeploymentIdentity $Root $ExpectedChannel
    $runtimeLog = Join-Path $Root 'log'
    $summaryDirectory = $runtimeLog
    $roots = @(
        [pscustomobject]@{ Name = 'runtime-log'; Path = $runtimeLog; Scope = 'runtime' },
        [pscustomobject]@{ Name = 'evidence'; Path = (Join-Path $Root 'evidence'); Scope = 'evidence' },
        [pscustomobject]@{ Name = 'ocr'; Path = (Join-Path $Root 'ocr_res'); Scope = 'ocr' },
        [pscustomobject]@{ Name = 'debug-mouse'; Path = (Join-Path (Join-Path $Root 'debug') 'mouse'); Scope = 'debug-mouse' },
        [pscustomobject]@{ Name = 'shared-game-logs'; Path = (Get-CanonicalPath $SharedRoot); Scope = 'shared-game-log' }
    )
    $roots += @(Get-DiagnosticArchiveRoots $ArchiveRoot $ExpectedChannel)
    $active = [System.Collections.Generic.List[string]]::new()
    $active.Add((Join-Path $runtimeLog 'hs_script.log'))

    $runtimeKey = Get-RuntimeKey $Root
    $diagnosticLogs = $null
    $diagnosticArtifacts = $null
    # The active deployment launcher may select a different fixed volume. Resolve
    # it with the same checked-in policy for every channel. If an older runtime
    # lacks the policy file, keep the C: roots covered and do not invent a D:
    # path; new bulky writes are therefore still fail-closed.
    $contract = Join-Path $Root 'beta-temp-policy.ps1'
    if (Test-Path -LiteralPath $contract -PathType Leaf) {
        . $contract
        $volumes = @(Get-CimInstance -ClassName Win32_LogicalDisk -Filter 'DriveType=3' -ErrorAction Stop | Select-Object DeviceID, FreeSpace, DriveType)
        $diagnosticLogs = Get-HsScriptDiagnosticLogDirectory -Channel $ExpectedChannel -RuntimeKey $runtimeKey -RuntimeDirectory $Root -FixedVolumes $volumes
        $diagnosticArtifacts = Get-HsScriptDiagnosticArtifactRoot -Channel $ExpectedChannel -RuntimeKey $runtimeKey -RuntimeDirectory $Root -FixedVolumes $volumes
    }
    if (-not [string]::IsNullOrWhiteSpace([string]$diagnosticLogs)) {
        $roots += [pscustomobject]@{ Name = "$ExpectedChannel-runtime-log"; Path = (Join-Path $diagnosticLogs 'runtime-log'); Scope = 'runtime' }
        $summaryDirectory = Join-Path $diagnosticLogs 'runtime-log'
        $roots += [pscustomobject]@{ Name = "$ExpectedChannel-external-log"; Path = $diagnosticLogs; Scope = 'external-log' }
        $active.Add((Join-Path $diagnosticLogs 'runtime-log\hs_script.log'))
        $active.Add((Join-Path $diagnosticLogs 'app\hs_script.log'))
        $active.Add((Join-Path $diagnosticLogs 'guardian-state.json'))
        $active.Add((Join-Path $diagnosticLogs 'launcher-selection.log'))
    }
    if (-not [string]::IsNullOrWhiteSpace([string]$diagnosticArtifacts)) {
        foreach ($category in $ArtifactCategories) {
            $roots += [pscustomobject]@{ Name = "$ExpectedChannel-artifact-$category"; Path = (Join-Path $diagnosticArtifacts $category); Scope = 'artifact' }
        }
        if ($ExpectedChannel -eq 'beta') {
            # Loose hs-debug desktop captures sit directly under the shared
            # artifacts root (grandparent of Beta\<hash>); only direct
            # desktop-*.png children are eligible, never sibling channels.
            $artifactsGrandparent = Split-Path -Parent (Split-Path -Parent (Get-CanonicalPath $diagnosticArtifacts))
            if (-not [string]::IsNullOrWhiteSpace($artifactsGrandparent)) {
                $roots += [pscustomobject]@{ Name = 'desktop-captures'; Path = $artifactsGrandparent; Scope = 'desktop-capture' }
            }
        }
    }
    if ($ExpectedChannel -eq 'beta' -and -not [string]::IsNullOrWhiteSpace($LegacyRoot)) {
        # Stale pre-migration diagnostics copy; beta-only so the three
        # channel cleaners never race the same files. Only the Artifacts
        # and Logs subtrees are eligible, never root migration manifests.
        $legacyCanonical = Get-CanonicalPath $LegacyRoot
        $roots += [pscustomobject]@{ Name = 'legacy-diagnostics-artifacts'; Path = (Join-Path $legacyCanonical 'Artifacts'); Scope = 'legacy-diagnostics' }
        $roots += [pscustomobject]@{ Name = 'legacy-diagnostics-logs'; Path = (Join-Path $legacyCanonical 'Logs'); Scope = 'legacy-diagnostics' }
    }

    $summaryName = 'diagnostic-retention-' + $Now.ToLocalTime().ToString('yyyyMMdd-HH') + '.log'
    $summaryPath = Join-Path $summaryDirectory $summaryName
    $active.Add($summaryPath)

    $cutoff = $Now.ToUniversalTime().AddDays(-$RetentionDays)
    $deleted = 0
    $bytes = [long]0
    $errors = 0
    $diagnostics = [System.Collections.Generic.List[string]]::new()
    $errorGroups = @{}
    $rootCounts = @{}
    function Add-RootCount([string]$Name, [string]$Field, [long]$Amount = 1) {
        if (-not $rootCounts.ContainsKey($Name)) { $rootCounts[$Name] = @{ examined=0; expired=0; deleted=0; locked=0; disappeared=0; reparse=0; errors=0 } }
        $rootCounts[$Name][$Field] += $Amount
    }
    function Add-RunError([string]$Name, [string]$Stage, [string]$Path, [System.Exception]$Exception) {
        $errors++
        Add-RootCount $Name 'errors'
        $key = Get-ErrorKey $Name $Stage $Exception
        if (-not $errorGroups.ContainsKey($key)) { $errorGroups[$key] = @{ count=0; samples=[System.Collections.Generic.List[string]]::new() } }
        $errorGroups[$key].count++
        if ($errorGroups[$key].samples.Count -lt 3) {
            $relative = $Path
            if ($Path.StartsWith($Root, [System.StringComparison]::OrdinalIgnoreCase)) { $relative = $Path.Substring($Root.Length).TrimStart('\') }
            $errorGroups[$key].samples.Add($relative)
        }
    }
    foreach ($candidateRoot in $roots) {
        if ($deleted -ge $Limit -or -not (Test-Path -LiteralPath $candidateRoot.Path -PathType Container)) { continue }
        $rootPath = Get-CanonicalPath $candidateRoot.Path
        if (Test-ReparsePath $rootPath) { Add-RootCount $candidateRoot.Name 'reparse'; continue }
        $stack = [System.Collections.Generic.Stack[string]]::new()
        $stack.Push($rootPath)
        while ($stack.Count -gt 0 -and $deleted -lt $Limit) {
            $directory = $stack.Pop()
            try { $entries = [System.IO.Directory]::EnumerateFileSystemEntries($directory) } catch { Add-RunError $candidateRoot.Name 'enumerate' $directory (Get-UnderlyingException $_.Exception); continue }
            foreach ($entry in $entries) {
                if ($deleted -ge $Limit) { break }
                try {
                    Add-RootCount $candidateRoot.Name 'examined'
                    if (-not [string]::IsNullOrWhiteSpace($TestOnlyDisappearParentPath) -and $entry -ieq $TestOnlyDisappearParentPath) {
                        $testParent = [System.IO.Path]::GetDirectoryName($entry)
                        $parentEntries = @([System.IO.Directory]::GetFileSystemEntries($testParent))
                        if ($parentEntries.Count -ne 1 -or $parentEntries[0] -ine $entry) { throw 'Test-only parent disappearance fixture must be the sole entry in its directory.' }
                        [System.IO.Directory]::Delete($testParent, $true)
                    }
                    $attributes = [System.IO.File]::GetAttributes($entry)
                    if (($attributes -band [System.IO.FileAttributes]::ReparsePoint) -ne 0) { Add-RootCount $candidateRoot.Name 'reparse'; continue }
                    if (($attributes -band [System.IO.FileAttributes]::Directory) -ne 0) {
                        $leaf = [System.IO.Path]::GetFileName($entry)
                        if ($candidateRoot.Scope -eq 'desktop-capture') { continue }
                        if ($candidateRoot.Scope -eq 'external-log' -and $directory -ieq $rootPath -and $leaf -ine 'app') { continue }
                        if ($candidateRoot.Scope -eq 'runtime' -and $directory -ieq $rootPath -and $leaf.ToLowerInvariant() -notin $RuntimeDiagnosticDirectories) { continue }
                        $stack.Push($entry)
                        continue
                    }
                    if (-not (Test-AllowedDiagnostic $entry $rootPath $candidateRoot.Scope)) { continue }
                    $info = [System.IO.FileInfo]::new($entry)
                    # Content-age semantics: expiry is by last-write time.
                    # Zeroed/implausible/future timestamps (observed on fresh
                    # replay screenshots) fail closed: never delete.
                    if ($info.LastWriteTimeUtc.Year -lt 2000 -or $info.CreationTimeUtc.Year -lt 2000 -or
                        $info.LastWriteTimeUtc -gt $Now.AddDays(1) -or
                        $info.LastWriteTimeUtc -ge $cutoff) { continue }
                    Add-RootCount $candidateRoot.Name 'expired'
                    if (Test-ActiveFile $entry $active.ToArray()) { continue }
                    $probe = Test-ExclusiveOpen $entry
                    if (-not $probe.Opened) {
                        if (($probe.Exception -is [System.IO.FileNotFoundException] -or $probe.Exception -is [System.IO.DirectoryNotFoundException]) -and (Test-EnumeratedPathDisappeared $entry)) { Add-RootCount $candidateRoot.Name 'disappeared'; continue }
                        if ($probe.Exception -is [System.UnauthorizedAccessException]) { Add-RunError $candidateRoot.Name 'open-probe' $entry $probe.Exception; continue }
                        if ($probe.Exception -is [System.IO.IOException] -and (($probe.Exception.HResult -band 0xffffffffL) -in @(0x80070020L, 0x80070021L))) { Add-RootCount $candidateRoot.Name 'locked'; continue }
                        Add-RunError $candidateRoot.Name 'open-probe' $entry $probe.Exception; continue
                    }
                    $length = $info.Length
                    if (-not [string]::IsNullOrWhiteSpace($TestOnlyDisappearPath) -and $entry -ieq $TestOnlyDisappearPath) {
                        [System.IO.File]::Delete($entry)
                        Add-RootCount $candidateRoot.Name 'disappeared'
                        continue
                    }
                    [System.IO.File]::Delete($entry)
                    $deleted++
                    Add-RootCount $candidateRoot.Name 'deleted'
                    $bytes += $length
                } catch {
                    $exception = Get-UnderlyingException $_.Exception
                    if (($exception -is [System.IO.FileNotFoundException] -or $exception -is [System.IO.DirectoryNotFoundException]) -and (Test-EnumeratedPathDisappeared $entry)) { Add-RootCount $candidateRoot.Name 'disappeared'; continue }
                    Add-RunError $candidateRoot.Name 'metadata-or-delete' $entry $exception
                }
            }
        }
    }
    $storage = Invoke-StorageRetention $ExpectedChannel $Root $Now $ArchiveRoot $script:ScriptTempRootForRun ([string]$diagnosticArtifacts) $script:StorageDryRunForRun
    $summary = "DIAGNOSTIC_RETENTION channel=$ExpectedChannel time=$($Now.ToUniversalTime().ToString('o')) cutoff=$($cutoff.ToString('o')) deleted=$deleted bytesDeleted=$bytes errors=$errors storageDeleted=$($storage.deleted) storageBytes=$($storage.bytes) storageErrors=$($storage.errors) storageCandidates=$($storage.candidates)"
    Write-DurableSummary $summaryPath $summary
    foreach ($name in ($rootCounts.Keys | Sort-Object)) {
        $c = $rootCounts[$name]
        Write-DurableSummary $summaryPath "DIAGNOSTIC_RETENTION_ROOT root=$name examined=$($c.examined) expired=$($c.expired) deleted=$($c.deleted) locked=$($c.locked) disappeared=$($c.disappeared) reparse=$($c.reparse) errors=$($c.errors)"
    }
    foreach ($key in ($errorGroups.Keys | Sort-Object)) {
        $samples = @($errorGroups[$key].samples | ForEach-Object { $_ -replace '[\r\n|]+', '_' }) -join '|'
        $diagnostics.Add("DIAGNOSTIC_RETENTION_ERROR count=$($errorGroups[$key].count) key=$key samplePaths=$samples")
    }
    foreach ($line in @($diagnostics | Select-Object -First 40)) { Write-DurableSummary $summaryPath $line }
    Write-Output $summary
}


function Get-ScriptVersion([string]$Name) {
    if ($Name -match 'v4\.16\.(\d+)') { return [int]$Matches[1] }
    return -1
}

function Get-TreeBytes([string]$Path) {
    $total = [long]0
    foreach ($file in [System.IO.Directory]::EnumerateFiles($Path, '*', [System.IO.SearchOption]::AllDirectories)) {
        try { $total += ([System.IO.FileInfo]::new($file)).Length } catch { }
    }
    return $total
}

# Count/age/size caps for non-diagnostic script storage. Returns
# @{deleted;bytes;errors;candidates}. Beta-only for shared roots so the
# three channel cleaners never race; each channel prunes its own zips.
function Invoke-StorageRetention([string]$ExpectedChannel, [string]$Root, [datetime]$Now, [string]$ArchiveRoot, [string]$TempRoot, [string]$ArtifactRoot, [bool]$DryRun) {
    $result = @{ deleted = 0; bytes = [long]0; errors = 0; candidates = 0 }
    $plan = [System.Collections.Generic.List[object]]::new()
    function Add-Plan([string]$Class, [string]$Path, [bool]$IsDir) {
        $bytes = if ($IsDir) { Get-TreeBytes $Path } else { ([System.IO.FileInfo]::new($Path)).Length }
        $plan.Add([pscustomobject]@{ Class = $Class; Path = $Path; IsDir = $IsDir; Bytes = [long]$bytes })
    }
    try {
        # Own runtime release zips: pin manifest version + newest others.
        $manifest = Get-Content -LiteralPath (Join-Path $Root 'deployment-manifest.json') -Raw | ConvertFrom-Json
        $currentVersion = Get-ScriptVersion ([string]$manifest.deploymentId)
        $zips = @(Get-ChildItem -LiteralPath $Root -File -Filter 'hs-script_*.zip' |
            Where-Object { (Get-ScriptVersion $_.Name) -ge 0 } |
            Sort-Object @{ Expression = { Get-ScriptVersion $_.Name }; Descending = $true }, LastWriteTimeUtc -Descending)
        $keep = @($zips | Where-Object { (Get-ScriptVersion $_.Name) -eq $currentVersion } | Select-Object -First 1)
        $keep += @($zips | Where-Object { $keep.FullName -notcontains $_.FullName } | Select-Object -First ($KeepRuntimeZips - $keep.Count))
        foreach ($zip in $zips) {
            if ($keep.FullName -notcontains $zip.FullName -and $zip.LastWriteTimeUtc -lt $Now.AddDays(-7)) {
                Add-Plan 'runtime-zip' $zip.FullName $false
            }
        }
        if ($ExpectedChannel -eq 'beta') {
            $outputs = Split-Path -Parent $Root
            # Sibling rollback runtime dirs: newest N per channel prefix.
            $rollbacks = @(Get-ChildItem -LiteralPath $outputs -Directory -Filter '*.rollback-*' |
                Where-Object { -not (Test-ReparsePath $_.FullName) })
            foreach ($group in ($rollbacks | Group-Object { $_.Name -replace '\.rollback-.*$', '' })) {
                $sorted = @($group.Group | Sort-Object {
                    $m = Join-Path $_.FullName 'deployment-manifest.json'
                    if (Test-Path -LiteralPath $m) { [datetime](Get-Content -LiteralPath $m -Raw | ConvertFrom-Json).generatedAt }
                    elseif ($_.Name -match '\.rollback-(\d{8})-') { [datetime]::ParseExact($Matches[1], 'yyyyMMdd', $null) }
                    else { $_.LastWriteTimeUtc }
                } -Descending)
                foreach ($dir in @($sorted | Select-Object -Skip $KeepRollbackDirs)) {
                    # Age from manifest, not dir mtime: partial deletion or
                    # copying refreshes mtime and would exempt it forever.
                    $m = Join-Path $dir.FullName 'deployment-manifest.json'
                    $ageRef = if (Test-Path -LiteralPath $m) { [datetime](Get-Content -LiteralPath $m -Raw | ConvertFrom-Json).generatedAt }
                        elseif ($dir.Name -match '\.rollback-(\d{8})-') { [datetime]::ParseExact($Matches[1], 'yyyyMMdd', $null) }
                        else { $dir.LastWriteTimeUtc }
                    if ($ageRef.ToUniversalTime() -lt $Now.AddDays(-7)) { Add-Plan 'rollback-dir' $dir.FullName $true }
                }
            }
            if (-not [string]::IsNullOrWhiteSpace($ArtifactRoot)) {
                # diagnosticArtifacts = ...\Beta\<hash>; Beta dir is its parent.
                $betaArtifacts = Split-Path -Parent (Get-CanonicalPath $ArtifactRoot)
                $portable = @(Get-ChildItem -LiteralPath $betaArtifacts -Directory -Filter 'portable*' |
                    Where-Object { (Get-ScriptVersion $_.Name) -ge 0 -and -not (Test-ReparsePath $_.FullName) } |
                    Sort-Object @{ Expression = { Get-ScriptVersion $_.Name }; Descending = $true })
                foreach ($dir in @($portable | Select-Object -Skip $KeepPortableDirs)) {
                    $ageRef = $dir.LastWriteTimeUtc
                    if ($dir.Name -match '-(\d{8})$') {
                        $parsed = [datetime]::MinValue
                        if ([datetime]::TryParseExact($Matches[1], 'yyyyMMdd', $null, 'None', [ref]$parsed)) { $ageRef = $parsed.ToUniversalTime() }
                    }
                    if ($ageRef -lt $Now.AddDays(-7)) { Add-Plan 'portable-dir' $dir.FullName $true }
                }
                $bundleRoot = Join-Path $betaArtifacts 'release-bundle-archive'
                if (Test-Path -LiteralPath $bundleRoot -PathType Container) {
                    $bundleFiles = @(Get-ChildItem -LiteralPath $bundleRoot -Recurse -File |
                        Where-Object { $_.Extension -in @('.zip', '.jar') -and (Get-ScriptVersion $_.Name) -ge 0 })
                    $keepVersions = @($bundleFiles | ForEach-Object { Get-ScriptVersion $_.Name } |
                        Sort-Object -Unique -Descending | Select-Object -First $KeepReleaseVersions)
                    foreach ($file in $bundleFiles) {
                        if ((Get-ScriptVersion $file.Name) -notin $keepVersions -and $file.LastWriteTimeUtc -lt $Now.AddDays(-14)) {
                            Add-Plan 'release-bundle' $file.FullName $false
                        }
                    }
                }
                foreach ($name in @('deployment-temp')) {
                    $dir = Join-Path $betaArtifacts $name
                    if (Test-Path -LiteralPath $dir -PathType Container) {
                        foreach ($file in @(Get-ChildItem -LiteralPath $dir -Recurse -File |
                            Where-Object { $_.LastWriteTimeUtc -lt $Now.AddDays(-14) })) {
                            Add-Plan 'deploy-temp' $file.FullName $false
                        }
                    }
                }
                # Live artifact size cap: oldest-first, >14d, never unknown-states.
                $capCategories = @('mcts-replay', 'game-results', 'mulligan', 'debug-screenshots')
                $all = @()
                foreach ($category in $capCategories) {
                    $catRoot = Join-Path $ArtifactRoot $category
                    if (Test-Path -LiteralPath $catRoot -PathType Container) {
                        $all += @(Get-ChildItem -LiteralPath $catRoot -Recurse -File)
                    }
                }
                $unknownRoot = Join-Path $ArtifactRoot 'unknown-states'
                $unknownBytes = if (Test-Path -LiteralPath $unknownRoot) { Get-TreeBytes $unknownRoot } else { 0 }
                $total = $unknownBytes + [long](($all | Measure-Object Length -Sum).Sum)
                if ($total -gt $ArtifactSizeCapBytes) {
                    foreach ($file in @($all | Where-Object {
                        $_.LastWriteTimeUtc.Year -ge 2000 -and $_.LastWriteTimeUtc -lt $Now.AddDays(-14) -and
                        $_.Extension.ToLowerInvariant() -in $SupportedExtensions
                    } | Sort-Object LastWriteTimeUtc)) {
                        if ($total -le $ArtifactSizeCapBytes) { break }
                        Add-Plan 'artifact-size-cap' $file.FullName $false
                        $total -= $file.Length
                    }
                }
            }
            $stageRoot = Join-Path (Get-CanonicalPath $ArchiveRoot) 'Temp'
            if (Test-Path -LiteralPath $stageRoot -PathType Container) {
                foreach ($dir in @(Get-ChildItem -LiteralPath $stageRoot -Directory -Filter 'hs-rc-promotion-stage-*' |
                    Where-Object { $_.LastWriteTimeUtc -lt $Now.AddDays(-$StageRetentionDays) -and -not (Test-ReparsePath $_.FullName) })) {
                    Add-Plan 'promotion-stage' $dir.FullName $true
                }
            }
            # Worktree build outputs: target/ is regenerable. Only in
            # worktrees inactive >30d (dir mtime); source/dirty state is
            # never touched, worktree dirs themselves never deleted.
            $wtRoot = $script:WorktreesRootForRun
            if (-not [string]::IsNullOrWhiteSpace($wtRoot) -and (Test-Path -LiteralPath $wtRoot -PathType Container)) {
                foreach ($wt in @(Get-ChildItem -LiteralPath $wtRoot -Directory |
                    Where-Object { $_.LastWriteTimeUtc -lt $Now.AddDays(-30) -and -not (Test-ReparsePath $_.FullName) })) {
                    foreach ($target in @(Get-ChildItem -LiteralPath $wt.FullName -Directory -Filter 'target' -Recurse -Depth 2 -ErrorAction SilentlyContinue)) {
                        Add-Plan 'worktree-target' $target.FullName $true
                    }
                }
            }
            if (-not [string]::IsNullOrWhiteSpace($TempRoot) -and (Test-Path -LiteralPath $TempRoot -PathType Container)) {
                foreach ($file in @(Get-ChildItem -LiteralPath $TempRoot -Recurse -File |
                    Where-Object { $_.Extension -in @('.dll', '.lck', '.tmp') -and $_.LastWriteTimeUtc -lt $Now.AddDays(-$StageRetentionDays) })) {
                    Add-Plan 'script-temp' $file.FullName $false
                }
            }
        }
    } catch {
        $result.errors++
        Write-Output "STORAGE_RETENTION_PLAN_ERROR channel=$ExpectedChannel error=$($_.Exception.Message)"
        return $result
    }
    $result.candidates = $plan.Count
    $planBytes = [long](($plan | Measure-Object Bytes -Sum).Sum)
    foreach ($group in ($plan | Group-Object Class)) {
        Write-Output "STORAGE_RETENTION_PLAN channel=$ExpectedChannel class=$($group.Name) n=$($group.Count) bytes=$([long](($group.Group | Measure-Object Bytes -Sum).Sum)) dryRun=$DryRun"
    }
    if ($planBytes -gt $StorageRunByteCap) {
        $result.errors++
        Write-Output "STORAGE_RETENTION_ABORT channel=$ExpectedChannel planBytes=$planBytes cap=$StorageRunByteCap"
        return $result
    }
    if ($DryRun) { return $result }
    foreach ($item in $plan) {
        try {
            if (Test-ReparsePath $item.Path) { continue }
            if (-not $item.IsDir) {
                $probe = Test-ExclusiveOpen $item.Path
                if (-not $probe.Opened) { continue }
            }
            if ($item.IsDir) {
                # Robust tree delete: clear read-only, files first, then
                # directories bottom-up. Directory.Delete(recursive)
                # aborts midway on read-only files, leaving a husk whose
                # refreshed mtime then exempts it from age floors.
                $longRoot = '\\?\' + $item.Path
                foreach ($file in [System.IO.Directory]::EnumerateFiles($longRoot, '*', [System.IO.SearchOption]::AllDirectories)) {
                    try { [System.IO.File]::SetAttributes($file, [System.IO.FileAttributes]::Normal); [System.IO.File]::Delete($file) } catch { $result.errors++ }
                }
                $dirs = @([System.IO.Directory]::EnumerateDirectories($longRoot, '*', [System.IO.SearchOption]::AllDirectories)) | Sort-Object Length -Descending
                foreach ($dir in $dirs) { try { [System.IO.Directory]::Delete($dir, $false) } catch { $result.errors++ } }
                [System.IO.Directory]::Delete($longRoot, $false)
            }
            else { [System.IO.File]::Delete($item.Path) }
            $result.deleted++
            $result.bytes += $item.Bytes
        } catch { $result.errors++ }
    }
    return $result
}

function Get-TaskName([string]$TaskChannel) {
    $sid = [System.Security.Principal.WindowsIdentity]::GetCurrent().User.Value
    return "$TaskPrefix$sid.$TaskChannel"
}

function Resolve-TaskAccountSid([string]$Identity) {
    $identity = $Identity.Trim()
    if ($identity -match '^S-\d-') {
        return ([System.Security.Principal.SecurityIdentifier]::new($identity)).Value
    }
    return ([System.Security.Principal.NTAccount]::new($identity)).Translate([System.Security.Principal.SecurityIdentifier]).Value
}

function Get-LogonTriggerUserIds([string]$TaskName) {
    $xmlText = Export-ScheduledTask -TaskName $TaskName -ErrorAction Stop
    [xml]$taskXml = $xmlText
    $namespaces = [System.Xml.XmlNamespaceManager]::new($taskXml.NameTable)
    $namespaces.AddNamespace('task', 'http://schemas.microsoft.com/windows/2004/02/mit/task')
    return @($taskXml.SelectNodes('//task:LogonTrigger/task:UserId', $namespaces) | ForEach-Object { $_.InnerText.Trim() } | Where-Object { -not [string]::IsNullOrWhiteSpace($_) })
}

function Get-DailyTriggerHours([object[]]$Triggers) {
    return @($Triggers | Where-Object { $_.CimClass.CimClassName -eq 'MSFT_TaskDailyTrigger' } |
        ForEach-Object { ([datetimeoffset]::Parse([string]$_.StartBoundary)).ToLocalTime().ToString('HH:mm') } |
        Sort-Object -Unique)
}

function Get-TaskDefinition([string]$TaskChannel, [string]$Root, [string]$SharedRoot, [string]$ArchiveRoot) {
    $powershell = Join-Path $env:SystemRoot 'System32\WindowsPowerShell\v1.0\powershell.exe'
    $script = Join-Path $Root 'diagnostic-retention.ps1'
    $arguments = "-WindowStyle Hidden -NoLogo -NoProfile -NonInteractive -ExecutionPolicy Bypass -File `"$script`" -Channel $TaskChannel -RuntimeRoot `"$Root`" -SharedGameLogRoot `"$SharedRoot`" -DiagnosticArchiveRoot `"$ArchiveRoot`""
    $action = New-ScheduledTaskAction -Execute $powershell -Argument $arguments -WorkingDirectory $Root
    $triggers = @(
        (New-ScheduledTaskTrigger -Daily -At '00:00'),
        (New-ScheduledTaskTrigger -Daily -At '06:00'),
        (New-ScheduledTaskTrigger -Daily -At '12:00'),
        (New-ScheduledTaskTrigger -Daily -At '18:00'),
        (New-ScheduledTaskTrigger -AtLogOn -User ([System.Security.Principal.WindowsIdentity]::GetCurrent().Name))
    )
    $principal = New-ScheduledTaskPrincipal -UserId ([System.Security.Principal.WindowsIdentity]::GetCurrent().Name) -LogonType Interactive -RunLevel Limited
    $settings = New-ScheduledTaskSettingsSet -StartWhenAvailable -ExecutionTimeLimit (New-TimeSpan -Hours 1) -MultipleInstances IgnoreNew
    return New-ScheduledTask -Action $action -Trigger $triggers -Principal $principal -Settings $settings
}

if ([string]::IsNullOrWhiteSpace($Channel)) { throw 'Channel is required.' }
$RuntimeRoot = Get-CanonicalPath $RuntimeRoot
Assert-DeploymentIdentity $RuntimeRoot $Channel
if ([string]::IsNullOrWhiteSpace($TaskNameOverride)) {
    $taskName = Get-TaskName $Channel
} else {
    if ($TaskNameOverride -notmatch '^CodexProbe\.DiagnosticRetention\.[0-9a-fA-F]{32}$') {
        throw 'TaskNameOverride is restricted to unique CodexProbe diagnostic-retention test tasks.'
    }
    $taskName = $TaskNameOverride
}

if (-not [string]::IsNullOrWhiteSpace($TestOnlyDisappearBeforeDeletePath)) {
    $testOnlyPath = Get-CanonicalPath $TestOnlyDisappearBeforeDeletePath
    $tempPrefix = (Get-CanonicalPath ([System.IO.Path]::GetTempPath())) + '\'
    if (-not $testOnlyPath.StartsWith($tempPrefix, [System.StringComparison]::OrdinalIgnoreCase) -or
        -not (Test-Path -LiteralPath $testOnlyPath -PathType Leaf) -or (Test-ReparsePath $testOnlyPath)) {
        throw 'TestOnlyDisappearBeforeDeletePath must name an existing, non-reparse file under the system temporary directory.'
    }
} else { $testOnlyPath = '' }

if (-not [string]::IsNullOrWhiteSpace($TestOnlyDisappearParentBeforeMetadataPath)) {
    $testOnlyParentPath = Get-CanonicalPath $TestOnlyDisappearParentBeforeMetadataPath
    $tempPrefix = (Get-CanonicalPath ([System.IO.Path]::GetTempPath())) + '\'
    if (-not $testOnlyParentPath.StartsWith($tempPrefix, [System.StringComparison]::OrdinalIgnoreCase) -or
        -not (Test-Path -LiteralPath $testOnlyParentPath -PathType Leaf) -or (Test-ReparsePath $testOnlyParentPath)) {
        throw 'TestOnlyDisappearParentBeforeMetadataPath must name an existing, non-reparse file under the system temporary directory.'
    }
} else { $testOnlyParentPath = '' }

if ($DescribeTask) {
    $definition = Get-TaskDefinition $Channel $RuntimeRoot $SharedGameLogRoot $DiagnosticArchiveRoot
    [pscustomobject]@{
        Name = $taskName
        Execute = $definition.Actions[0].Execute
        Arguments = $definition.Actions[0].Arguments
        TriggerCount = $definition.Triggers.Count
        DailyTriggerHours = (Get-DailyTriggerHours $definition.Triggers)
        LogonTriggerCount = @($definition.Triggers | Where-Object { $_.CimClass.CimClassName -eq 'MSFT_TaskLogonTrigger' }).Count
        LogonTriggerUserIds = @($definition.Triggers | Where-Object { $_.CimClass.CimClassName -eq 'MSFT_TaskLogonTrigger' } | ForEach-Object { $_.UserId })
        StartWhenAvailable = [bool]$definition.Settings.StartWhenAvailable
        RunLevel = [string]$definition.Principal.RunLevel
        LogonType = [string]$definition.Principal.LogonType
        UserId = [string]$definition.Principal.UserId
    }
    exit 0
}
if ($InstallTask) {
    $definition = Get-TaskDefinition $Channel $RuntimeRoot $SharedGameLogRoot $DiagnosticArchiveRoot
    Register-ScheduledTask -TaskName $taskName -InputObject $definition -Force | Out-Null
}
if ($VerifyTask -or $InstallTask) {
    $task = Get-ScheduledTask -TaskName $taskName -ErrorAction SilentlyContinue
    if ($null -eq $task) { throw "Diagnostic retention task is missing: $taskName" }
    if ([string]$task.State -eq 'Disabled') { throw "Diagnostic retention task is disabled: $taskName" }
    $expectedScript = Join-Path $RuntimeRoot 'diagnostic-retention.ps1'
    if ($task.Actions.Count -ne 1 -or $task.Actions[0].Execute -notlike '*\powershell.exe' -or
        $task.Actions[0].Arguments -notlike "*`"$expectedScript`"*" -or
        $task.Actions[0].Arguments -notlike "*-Channel $Channel*") {
        throw "Diagnostic retention task action mismatch: $taskName"
    }
    $hours = @(Get-DailyTriggerHours $task.Triggers)
    if (($hours -join ',') -ne '00:00,06:00,12:00,18:00' -or
        @($task.Triggers | Where-Object { $_.CimClass.CimClassName -eq 'MSFT_TaskLogonTrigger' }).Count -lt 1) {
        throw "Diagnostic retention task cadence/logon triggers incomplete: $taskName"
    }
    $currentUser = [System.Security.Principal.WindowsIdentity]::GetCurrent().Name
    $currentUserSid = [System.Security.Principal.WindowsIdentity]::GetCurrent().User.Value
    try {
        $principalSid = Resolve-TaskAccountSid ([string]$task.Principal.UserId)
        $logonTriggerUsers = @(Get-LogonTriggerUserIds $taskName)
        $logonTriggerSids = @($logonTriggerUsers | ForEach-Object { Resolve-TaskAccountSid $_ } | Sort-Object -Unique)
    } catch {
        throw "Diagnostic retention task identity could not be resolved: $taskName ($($_.Exception.Message))"
    }
    if ($principalSid -ne $currentUserSid -or
        [string]$task.Principal.LogonType -ne 'Interactive' -or
        [string]$task.Principal.RunLevel -ne 'Limited' -or
        $logonTriggerUsers.Count -ne 1 -or $logonTriggerSids.Count -ne 1 -or $logonTriggerSids[0] -ne $currentUserSid) {
        throw "Diagnostic retention task principal/logon trigger is not scoped to the current least-privilege user: $taskName"
    }
    if (-not [bool]$task.Settings.StartWhenAvailable) { throw "Diagnostic retention task does not catch up missed runs: $taskName" }
    Write-Output "DIAGNOSTIC_RETENTION_TASK_VERIFIED name=$taskName runtime=$RuntimeRoot principalSid=$currentUserSid logonTriggerSid=$($logonTriggerSids[0])"
    exit 0
}

$script:ScriptTempRootForRun = $ScriptTempRoot
$script:WorktreesRootForRun = $WorktreesRoot
$script:StorageDryRunForRun = [bool]$StorageDryRun
Invoke-DiagnosticRetention $Channel $RuntimeRoot $NowUtc $MaxDeletes $SharedGameLogRoot $DiagnosticArchiveRoot $testOnlyPath $testOnlyParentPath $LegacyDiagnosticsRoot
