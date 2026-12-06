$ErrorActionPreference = 'Stop'
$projectRoot = [System.IO.Path]::GetFullPath((Join-Path $PSScriptRoot '..'))
$config = Get-Content -LiteralPath (Join-Path $projectRoot 'release-channel.json') -Raw | ConvertFrom-Json
$currentBranch = (& git -C $projectRoot branch --show-current | Out-String).Trim()
if ($config.branch -ne $currentBranch) {
    throw "release-channel.json branch '$($config.branch)' does not match current Git branch '$currentBranch'"
}
if ($config.channel -ne 'beta' -or $config.branch -notlike 'beta/*' -or $config.branch -like 'beta/release-candidate-*') {
    throw 'Current Beta source metadata does not identify a non-RC Beta branch'
}
if ($config.runtimeDirectoryName -ne 'Hearthstone Script Beta' -or
    $config.shortcutName -ne 'Hearthstone Script Beta.lnk' -or
    $config.iconFileName -ne 'hs-script-beta.ico') {
    throw 'Beta runtime, shortcut, or icon identity is incorrect'
}

$selectorHelper = Get-Content -LiteralPath (Join-Path $projectRoot 'hs-script-app/src/main/resources/bat/set-beta-selector.ps1') -Raw
$selectorCommand = Get-Content -LiteralPath (Join-Path $projectRoot 'hs-script-app/src/main/java/club/xiaojiawei/hsscript/status/BetaSelectorCommand.kt') -Raw
$selectorPolicy = Get-Content -LiteralPath (Join-Path $projectRoot 'hs-script-app/src/main/java/club/xiaojiawei/hsscript/status/BetaSelectorCommandPolicy.kt') -Raw
if (-not $selectorHelper.Contains("ValidateSet('CASUAL', 'WILD')") -or
    -not $selectorCommand.Contains('const val CASUAL_MODE = "CASUAL"') -or
    -not $selectorCommand.Contains('const val WILD_MODE = "WILD"') -or
    -not $selectorCommand.Contains('setOf(CASUAL_MODE, WILD_MODE)') -or
    -not $selectorPolicy.Contains('request.runMode !in BetaSelectorAllowlist.runModes')) {
    throw 'Beta selector release contract does not explicitly allow only the supported Casual/WILD modes'
}
if (-not $selectorHelper.Contains('[string]$manifest.releaseChannel -cne ''beta''') -or
    -not $selectorHelper.Contains('[string]$buildInfo.channel -cne ''beta''')) {
    throw 'Beta WILD selector helper must remain bound to exact Beta manifest/JAR identity'
}
$controlScript = Get-Content -LiteralPath (Join-Path $projectRoot 'hs-script-app/src/main/resources/bat/beta-control.ps1') -Raw
$controlProtocol = Get-Content -LiteralPath (Join-Path $projectRoot 'hs-script-app/src/main/java/club/xiaojiawei/hsscript/status/BetaControlCommand.kt') -Raw
$controlWatcher = Get-Content -LiteralPath (Join-Path $projectRoot 'hs-script-app/src/main/java/club/xiaojiawei/hsscript/status/BetaControlCommandWatcher.kt') -Raw
if (-not $controlScript.Contains("ValidateSet('GetState','Start','Pause'") -or
    -not $controlScript.Contains('[string]$manifest.releaseChannel -cne ''beta''') -or
    -not $controlProtocol.Contains('const val GET_STATE = "GET_STATE"') -or
    -not $controlWatcher.Contains('request-replayed')) {
    throw 'Beta control bridge must remain explicitly allowlisted and Beta-identity bound'
}

& (Join-Path $projectRoot '.github/scripts/verify-release-channel.ps1') -BranchName $config.branch | Out-Null

# This test runs on Beta.  Validate the shared verifier's RC path with an
# isolated synthetic RC metadata fixture instead of pretending this checkout
# is any real or historical RC branch.
$rcMetadataRoot = Join-Path ([System.IO.Path]::GetTempPath()) ("hs-rc-channel-metadata-" + [guid]::NewGuid().ToString('N'))
try {
    $rcVerifierDirectory = Join-Path $rcMetadataRoot '.github/scripts'
    New-Item -ItemType Directory -Path $rcVerifierDirectory -Force | Out-Null
    [System.IO.File]::WriteAllText((Join-Path $rcMetadataRoot 'pom.xml'), @'
<project>
  <artifactId>hs-script</artifactId>
  <version>v4.16.711</version>
</project>
'@)
    [System.IO.File]::WriteAllText((Join-Path $rcMetadataRoot 'release-channel.json'), @'
{
  "schema": 1,
  "channel": "release-candidate",
  "branch": "beta/release-candidate-contract-test",
  "displayName": "Hearthstone Script Release Candidate",
  "runtimeDirectoryName": "Hearthstone Script Release Candidate",
  "shortcutName": "Hearthstone Script Release Candidate.lnk",
  "iconFileName": "hs-script-release-candidate.ico",
  "artifactLabel": "release-candidate"
}
'@)
    Copy-Item -LiteralPath (Join-Path $projectRoot '.github/scripts/verify-release-channel.ps1') -Destination $rcVerifierDirectory
    $rcBranch = 'beta/release-candidate-contract-test'
    & (Join-Path $rcVerifierDirectory 'verify-release-channel.ps1') -BranchName $rcBranch | Out-Null
} finally {
    if (Test-Path -LiteralPath $rcMetadataRoot) { Remove-Item -LiteralPath $rcMetadataRoot -Recurse -Force }
}

$deployScript = Get-Content -LiteralPath (Join-Path $projectRoot 'build-and-deploy.ps1') -Raw
$controlDeployGuard = $deployScript.IndexOf("if (`$Channel -eq 'beta')", [System.StringComparison]::Ordinal)
$controlSourceReference = $deployScript.IndexOf('Copy-Item -LiteralPath $betaControlCommandSource', [System.StringComparison]::Ordinal)
if ($controlDeployGuard -lt 0 -or $controlSourceReference -lt $controlDeployGuard) {
    throw 'Beta control bridge must be packaged only inside the Beta deployment branch'
}
$shortcutScript = Get-Content -LiteralPath (Join-Path $projectRoot 'sync-shortcuts.ps1') -Raw
$iconScript = Get-Content -LiteralPath (Join-Path $projectRoot 'tools/create-channel-icon.ps1') -Raw
if ($deployScript -notmatch "'release-candidate'") { throw 'Build/deploy does not allow the RC channel' }
if ($deployScript -notmatch "'release-candidate'\) \{ 'RC' \} else \{ 'B' \}") {
    throw 'Build/deploy does not request the distinct RC icon badge'
}
if (-not $deployScript.Contains('Copy-Item -LiteralPath $channelConfigPath -Destination') -or
    -not $deployScript.Contains("'release-channel.json') -Force")) {
    throw 'Build/deploy does not install channel identity metadata beside the launcher'
}
if (-not $deployScript.Contains('sync-shortcuts.ps1') -or
    -not $deployScript.Contains('-RuntimeRoot $runtimeRoot') -or
    -not $deployScript.Contains('-Channel $Channel')) {
    throw 'Build/deploy does not bind shortcut sync to the selected channel runtime'
}
foreach ($folder in @('GetFolderPath("Desktop")', 'Microsoft\Windows\Start Menu\Programs', 'User Pinned\TaskBar')) {
    if ($shortcutScript -notmatch [regex]::Escape($folder)) { throw "Shortcut sync is missing required location: $folder" }
}
if ($shortcutScript -notmatch 'System32\\wscript\.exe' -or
    -not $shortcutScript.Contains('$arguments = ''"'' + $launcher')) {
    throw 'Shortcuts must target wscript.exe with the canonical runtime-local VBS launcher'
}
if ($iconScript -notmatch "'RC'" -or $iconScript -notmatch 'DarkOrange') {
    throw 'RC icon badge is not distinct from Beta'
}

# Exercise the exact launcher manifest resolver with synthetic files under a
# temporary directory. No user runtime, shortcut, app, or game is touched.
. (Join-Path $projectRoot 'hs-script-app/src/main/resources/bat/deployment-contract.ps1')
$tempRoot = Join-Path ([System.IO.Path]::GetTempPath()) ("hs-rc-isolation-" + [guid]::NewGuid().ToString('N'))
$rcRoot = Join-Path $tempRoot 'Hearthstone Script Release Candidate'
$betaRoot = Join-Path $tempRoot 'Hearthstone Script Beta'
New-Item -ItemType Directory -Path $rcRoot, $betaRoot -Force | Out-Null
try {
    [System.IO.File]::WriteAllText((Join-Path $rcRoot 'rc.jar'), 'rc-artifact')
    [System.IO.File]::WriteAllText((Join-Path $rcRoot 'strategy-lib.jar'), 'same-strategy-artifact')
    [System.IO.File]::WriteAllText((Join-Path $rcRoot 'strategy-plugin.jar'), 'same-strategy-artifact')
    [System.IO.File]::WriteAllText((Join-Path $rcRoot 'card-sdk.jar'), 'card-sdk')
    $rcManifest = [ordered]@{
        schema = 1
        releaseChannel = 'release-candidate'
        runtimeDirectoryName = 'Hearthstone Script Release Candidate'
        appJar = 'rc.jar'
        appJarSha256 = (Get-FileHash -LiteralPath (Join-Path $rcRoot 'rc.jar') -Algorithm SHA256).Hash.ToLowerInvariant()
        strategyPluginLib = 'strategy-lib.jar'
        strategyPlugin = 'strategy-plugin.jar'
        strategyPluginSha256 = (Get-FileHash -LiteralPath (Join-Path $rcRoot 'strategy-lib.jar') -Algorithm SHA256).Hash.ToLowerInvariant()
        cardSdk = 'card-sdk.jar'
        cardSdkSha256 = (Get-FileHash -LiteralPath (Join-Path $rcRoot 'card-sdk.jar') -Algorithm SHA256).Hash.ToLowerInvariant()
        deploymentId = 'rc.jar|test'
    }
    $rcManifestPath = Join-Path $rcRoot 'deployment-manifest.json'
    $rcManifest | ConvertTo-Json | Set-Content -LiteralPath $rcManifestPath -Encoding UTF8
    $resolved = Resolve-Deployment $rcRoot
    if ($resolved.Manifest.releaseChannel -ne 'release-candidate' -or $resolved.Root -ne $rcRoot) {
        throw 'RC launcher did not resolve its own RC manifest'
    }

    Copy-Item -LiteralPath $rcManifestPath -Destination (Join-Path $betaRoot 'deployment-manifest.json')
    try {
        Resolve-Deployment $betaRoot | Out-Null
        throw 'Beta launcher accepted an RC manifest'
    } catch {
        if ($_.Exception.Message -eq 'Beta launcher accepted an RC manifest') { throw }
    }

    $wrongChannelManifest = $rcManifest | ConvertTo-Json | ConvertFrom-Json
    $wrongChannelManifest.releaseChannel = 'beta'
    $wrongChannelManifest.runtimeDirectoryName = 'Hearthstone Script Beta'
    $wrongChannelManifest | ConvertTo-Json | Set-Content -LiteralPath $rcManifestPath -Encoding UTF8
    try {
        Resolve-Deployment $rcRoot | Out-Null
        throw 'RC launcher accepted a Beta manifest'
    } catch {
        if ($_.Exception.Message -eq 'RC launcher accepted a Beta manifest') { throw }
    }
} finally {
    if (Test-Path -LiteralPath $tempRoot) { Remove-Item -LiteralPath $tempRoot -Recurse -Force }
}

Write-Output 'ReleaseChannelIsolation.Tests: PASS (RC metadata/verifier, isolated manifest resolution, RC-only identity/icon, three canonical launcher shortcuts)'
