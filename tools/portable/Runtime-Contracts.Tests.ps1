$ErrorActionPreference = 'Stop'
$repo = [IO.Path]::GetFullPath((Join-Path $PSScriptRoot '../..'))
$contracts = Import-PowerShellDataFile (Join-Path $PSScriptRoot 'Runtime-Contracts.psd1')
$required = @($contracts.RequiredScripts)
if (@($required | Sort-Object -Unique).Count -ne $required.Count) { throw 'Duplicate runtime contract.' }

# Independently derive installed script names from the release script.
$release = Get-Content -LiteralPath (Join-Path $repo 'build-and-deploy.ps1') -Raw
$installed = @([regex]::Matches($release, "Copy-Item[^\r\n]+-Destination \(Join-Path \`$runtimeRoot '([^']+\.(?:ps1|psm1|vbs|cmd|bat))'\)") | ForEach-Object { $_.Groups[1].Value })
if ($installed.Count -lt 10) { throw 'Could not identify release script contracts.' }
$bulkCopy = [regex]::Match($release, "foreach \(\`$item in @\(([^\r\n]+)\)\) \{")
if (!$bulkCopy.Success) { throw 'Could not identify release bulk-copy contracts.' }
$bulkScripts = @([regex]::Matches($bulkCopy.Groups[1].Value, "'([^']+\.(?:ps1|psm1|vbs|cmd|bat))'") | ForEach-Object { $_.Groups[1].Value })
if ($bulkScripts.Count -lt 4) { throw 'Could not identify release bulk-copy scripts.' }
foreach ($name in @($installed) + $bulkScripts) {
    if ($name -notin $required) { throw "Export contract omits deployed script: $name" }
}
foreach ($name in $required) {
    if (!(Test-Path -LiteralPath (Join-Path $repo "hs-script-app/src/main/resources/bat/$name") -PathType Leaf)) { throw "Contract source missing: $name" }
}

$tempBase = [IO.Path]::GetFullPath([IO.Path]::GetTempPath()).TrimEnd('\')
$temp = [IO.Path]::GetFullPath((Join-Path $tempBase ('portable-contract-test-' + [guid]::NewGuid().ToString('N'))))
if ((Split-Path -Parent $temp) -ne $tempBase) { throw 'Unsafe test root.' }
New-Item -ItemType Directory -Path $temp | Out-Null
try {
    $runtime = Join-Path $temp 'runtime'
    New-Item -ItemType Directory -Path $runtime | Out-Null
    foreach ($dir in @('config','data','lib','plugin','resources','aot','rollback-backups','log')) {
        New-Item -ItemType Directory -Path (Join-Path $runtime $dir) | Out-Null
    }
    foreach ($name in $required) { Set-Content -LiteralPath (Join-Path $runtime $name) -Value "fixture $name" }
    Set-Content -LiteralPath (Join-Path $runtime 'app.jar') -Value 'fixture jar'
    $hash = (Get-FileHash -LiteralPath (Join-Path $runtime 'app.jar') -Algorithm SHA256).Hash.ToLowerInvariant()
    @{ appJar='app.jar'; appJarSha256=$hash; releaseChannel='beta'; deploymentId='fixture' } | ConvertTo-Json | Set-Content -LiteralPath (Join-Path $runtime 'deployment-manifest.json')
    foreach ($name in @('hs-script.pid.json','runtime.lock','beta-ui-response.json')) { Set-Content -LiteralPath (Join-Path $runtime $name) -Value 'transient' }
    $zip = Join-Path $temp 'fixture.zip'
    & (Join-Path $PSScriptRoot 'Export-PortableBeta.ps1') -RuntimeRoot $runtime -OutputZip $zip
    $expanded = Join-Path $temp 'expanded'
    Expand-Archive -LiteralPath $zip -DestinationPath $expanded
    $manifest = Get-Content -LiteralPath (Join-Path $expanded 'portable-manifest.json') -Raw | ConvertFrom-Json
    foreach ($name in $required) {
        if ($name -notin $manifest.entries.path -or !(Test-Path -LiteralPath (Join-Path $expanded $name) -PathType Leaf)) { throw "Export omitted: $name" }
    }
    foreach ($name in @('hs-script.pid.json','runtime.lock','beta-ui-response.json')) {
        if ($name -in $manifest.entries.path) { throw "Transient file exported: $name" }
    }
    Remove-Item -LiteralPath (Join-Path $runtime 'beta-temp-policy.ps1')
    $rejected = $false
    try { & (Join-Path $PSScriptRoot 'Export-PortableBeta.ps1') -RuntimeRoot $runtime -OutputZip (Join-Path $temp 'missing.zip') }
    catch { if ($_.Exception.Message -notmatch 'Required runtime contract is missing: beta-temp-policy.ps1') { throw }; $rejected = $true }
    if (!$rejected) { throw 'Export accepted a missing runtime contract.' }
    Write-Output "PASS: $($required.Count) runtime scripts match release and ZIP; transient exclusions and missing-file rejection verified."
} finally {
    if ([IO.Path]::GetFullPath($temp) -eq $temp -and (Split-Path -Parent $temp) -eq $tempBase -and (Split-Path -Leaf $temp) -like 'portable-contract-test-*') {
        Remove-Item -LiteralPath $temp -Recurse -Force
    } else { throw 'Refusing cleanup outside test root.' }
}
