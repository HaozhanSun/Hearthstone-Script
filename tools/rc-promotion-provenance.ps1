function Invoke-RcProvenanceGit {
    param(
        [Parameter(Mandatory = $true)][string]$Root,
        [Parameter(Mandatory = $true)][string[]]$Arguments
    )

    $output = @(& git -C $Root @Arguments 2>&1)
    $exitCode = $LASTEXITCODE
    $text = ($output | ForEach-Object { [string]$_ }) -join [Environment]::NewLine
    if ($exitCode -ne 0) {
        throw "git $($Arguments -join ' ') failed in $Root (exit $exitCode): $text"
    }
    return $text.Trim()
}

function Assert-RcBranchProvenance {
    param(
        [Parameter(Mandatory = $true)][string]$Root,
        [Parameter(Mandatory = $true)][string]$BetaCommit,
        [Parameter(Mandatory = $true)][string]$BetaBranch,
        [Parameter(Mandatory = $true)][string]$RcCommit,
        [Parameter(Mandatory = $true)][string]$RcBranch
    )

    $ancestorOutput = @(& git -C $Root merge-base --is-ancestor $BetaCommit $RcCommit 2>&1)
    $ancestorExit = $LASTEXITCODE
    if ($ancestorExit -ne 0) {
        throw "Release Candidate branch does not contain the deployed Beta source as an ancestor: beta=$BetaCommit rc=$RcCommit"
    }

    $metadataText = Invoke-RcProvenanceGit -Root $Root -Arguments @('show', "$RcCommit`:release-channel.json")
    try { $metadata = $metadataText | ConvertFrom-Json }
    catch { throw "Release Candidate commit has invalid release-channel.json metadata: $($_.Exception.Message)" }
    if ($metadata.channel -cne 'release-candidate' -or $metadata.branch -cne $RcBranch -or
        $metadata.promotionSourceBranch -cne $BetaBranch -or $metadata.promotionSourceCommit -cne $BetaCommit) {
        throw "Release Candidate promotion metadata does not match the deployed Beta source: expectedBranch=$RcBranch expectedBetaBranch=$BetaBranch expectedBetaCommit=$BetaCommit"
    }

    $allowedPaths = @(
        'release-channel.json',
        'promote-beta-to-release-candidate.ps1',
        'tools/rc-promotion-provenance.ps1',
        'build-and-deploy.ps1',
        'tools/focused-test-selector.ps1',
        'tests/PromoteBetaToReleaseCandidate.Tests.ps1',
        'tests/BuildAndDeployVersion.Tests.ps1',
        'tests/ReleaseChannelIsolation.Tests.ps1',
        'hs-script-app/src/test/java/club/xiaojiawei/hsscript/InstanceIdentityIsolationTest.kt',
        'hs-script-app/src/test/java/club/xiaojiawei/hsscript/utils/GameResultScreenshotTest.kt'
    )
    $changedText = Invoke-RcProvenanceGit -Root $Root -Arguments @('diff', '--name-only', '--no-renames', $BetaCommit, $RcCommit, '--')
    $changedPaths = @($changedText -split "`r?`n" | Where-Object { -not [string]::IsNullOrWhiteSpace($_) })
    $unexpected = @($changedPaths | Where-Object { $_ -cnotin $allowedPaths })
    if ($unexpected.Count -gt 0) {
        throw "Release Candidate branch contains changes outside the reviewed promotion/validation allowlist: $($unexpected -join ', ')"
    }

    return [pscustomobject]@{
        BetaCommit = $BetaCommit
        RcCommit = $RcCommit
        ChangedPaths = $changedPaths
    }
}
