@{
    # Root-level scripts installed by build-and-deploy.ps1 and used by runtime entrypoints.
    RequiredScripts = @(
        'launch-as-admin.vbs'
        'launch-newest-as-admin.ps1'
        'deployment-contract.ps1'
        'launcher-guardian-policy.ps1'
        'run-debug.ps1'
        'run-debug.cmd'
        'debug-run-diagnostics.ps1'
        'debug-run-hardcap.psm1'
        'debug-run-hardcap-watchdog.ps1'
        'debug-run-hardcap-launcher.ps1'
        'beta-temp-policy.ps1'
        'diagnostic-retention.ps1'
        'set-beta-selector.ps1'
        'beta-ui-command.ps1'
        'beta-ui-window-capture.psm1'
        'beta-control.ps1'
        'create-aot.bat'
        'debug-hs-script.bat'
        'hs-script.bat'
        'unlock.bat'
    )
}
