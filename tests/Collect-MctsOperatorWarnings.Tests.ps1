$ErrorActionPreference = 'Stop'
$script = Join-Path $PSScriptRoot '../tools/collect-mcts-operator-warnings.ps1'
$base = [IO.Path]::GetFullPath([IO.Path]::GetTempPath()).TrimEnd('\')
$root = [IO.Path]::GetFullPath((Join-Path $base ('mcts-warning-test-' + [guid]::NewGuid().ToString('N'))))
if ((Split-Path -Parent $root) -ne $base) { throw 'Unsafe test root.' }
New-Item -ItemType Directory -Path $root | Out-Null
try {
    @(
        '2026-12-16 12:00:03.123 WARN MCTS_OPERATOR_WARNING name=Test Card kind=IDENTITY_FILTERED reason=ID_ONLY,UNKNOWN_ENTITY_NAME cardId=TEST_1 entityId=123 decisionId=abc'
        '2026-12-16 12:00:01.123 WARN MCTS_OPERATOR_WARNING name=Test Card kind=IDENTITY_FILTERED reason=ID_ONLY cardId=TEST_1 entityId=124 decisionId=def'
        '2026-12-16 12:00:02.123 WARN MCTS_OPERATOR_WARNING name=未识别卡牌 kind=IDENTITY reason= cardId= entityId=195 decisionId=ghi'
        '2026-12-16 12:00:04.123 WARN MCTS_OPERATOR_WARNING name=Broken'
        '2026-12-16 12:00:05.123 WARN CARD_ACTION_UNRECOGNIZED name=ignored'
    ) | Set-Content -LiteralPath (Join-Path $root 'hs_script.log') -Encoding UTF8
    $out = Join-Path $root 'report.jsonl'
    $summary = @(& $script -LogRoot $root -OutputFile $out)
    if (($summary -join ' ') -notmatch 'RAW_EVENTS=4 PARSED_EVENTS=3 UNPARSED=1 GROUPS=3') { throw 'Incorrect event totals.' }
    $rows = @(Get-Content -LiteralPath $out | ConvertFrom-Json)
    $repeated = @($rows | Where-Object { $_.cardId -eq 'TEST_1' -and $_.reason -eq 'ID_ONLY' })
    if ($repeated.Count -ne 1 -or $repeated[0].events -ne 2 -or $repeated[0].firstSeen -ne '2026-12-16 12:00:01.123' -or $repeated[0].lastSeen -ne '2026-12-16 12:00:03.123') { throw 'Grouping or time range failed.' }
    if (@($rows | Where-Object { $_.reason -eq 'UNSPECIFIED' -and $_.cardId -eq '' }).Count -ne 1) { throw 'Empty identity/reason failed.' }
    Write-Output 'PASS: grouped warning counts, multiple reasons, timestamps, empty fields and malformed lines.'
} finally {
    if ([IO.Path]::GetFullPath($root) -eq $root -and (Split-Path -Parent $root) -eq $base -and (Split-Path -Leaf $root) -like 'mcts-warning-test-*') {
        Remove-Item -LiteralPath $root -Recurse -Force
    } else { throw 'Refusing cleanup outside test root.' }
}
