[CmdletBinding()]
param(
    [Parameter(Mandatory)][string]$LogRoot,
    [Parameter(Mandatory)][string]$OutputFile
)

$ErrorActionPreference = 'Stop'
$files = @(Get-ChildItem -LiteralPath $LogRoot -Filter 'hs_script*.log' -File -Recurse | Sort-Object FullName)
$groups = @{}
$raw = 0
$parsed = 0
$unparsed = 0
foreach ($file in $files) {
    foreach ($line in Get-Content -LiteralPath $file.FullName) {
        if ($line -notmatch 'MCTS_OPERATOR_WARNING\s') { continue }
        $raw++
        # Names may contain spaces and reason or identity fields may be empty.
        $match = [regex]::Match($line, 'MCTS_OPERATOR_WARNING\s+name=(.*?)\s+kind=(IDENTITY_FILTERED|IDENTITY|FILTERED_PLAY)\s+reason=(.*?)\s+cardId=(.*?)\s+entityId=(.*?)(?:\s+decisionId=(\S*))?\s*$')
        if (!$match.Success) { $unparsed++; continue }
        $parsed++
        $name = $match.Groups[1].Value.Trim()
        $kind = $match.Groups[2].Value
        $cardId = $match.Groups[4].Value.Trim()
        $entityId = $match.Groups[5].Value.Trim()
        $reasons = @($match.Groups[3].Value.Split(',') | ForEach-Object { $_.Trim() } | Where-Object { $_ })
        if ($reasons.Count -eq 0) { $reasons = @('UNSPECIFIED') }
        $timestamp = if ($line -match '^(\d{4}-\d{2}-\d{2}[ T]\d{2}:\d{2}:\d{2}(?:[.,]\d+)?)') { $Matches[1] } else { '' }
        foreach ($reason in @($reasons | Select-Object -Unique)) {
            # Entity IDs are game-local, so use them only when no card ID or name is available.
            $identity = if ($cardId) { "ID:$cardId" } elseif ($name -and $name -ne '未识别卡牌' -and $name -notlike 'UNKNOWN*') { "NAME:$name" } else { 'UNKNOWN' }
            $key = @($identity, $name, $kind, $reason) | ConvertTo-Json -Compress
            if (!$groups.ContainsKey($key)) {
                $groups[$key] = [ordered]@{ cardId=$cardId; cardName=$name; kind=$kind; reason=$reason; events=0; firstSeen=$timestamp; lastSeen=$timestamp }
            }
            $group = $groups[$key]
            $group.events++
            if ($timestamp -and (!$group.firstSeen -or [string]::CompareOrdinal($timestamp, $group.firstSeen) -lt 0)) { $group.firstSeen = $timestamp }
            if ($timestamp -and (!$group.lastSeen -or [string]::CompareOrdinal($timestamp, $group.lastSeen) -gt 0)) { $group.lastSeen = $timestamp }
        }
    }
}
$output = [IO.Path]::GetFullPath($OutputFile)
[void][IO.Directory]::CreateDirectory([IO.Path]::GetDirectoryName($output))
$lines = @($groups.Values | Sort-Object @{ Expression = { -[int]$_.events } }, cardId, cardName, kind, reason | ForEach-Object { $_ | ConvertTo-Json -Compress })
[IO.File]::WriteAllText($output, ($lines -join [Environment]::NewLine), [Text.UTF8Encoding]::new($false))
Write-Output "FILES=$($files.Count) RAW_EVENTS=$raw PARSED_EVENTS=$parsed UNPARSED=$unparsed GROUPS=$($groups.Count)"
Write-Output "OUTPUT=$output"
