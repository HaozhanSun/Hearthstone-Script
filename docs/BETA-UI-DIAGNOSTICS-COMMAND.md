# Beta UI diagnostics command

The deployed `beta-ui-command.ps1` talks to one running Beta process through a
short-lived request/acknowledgement file pair. It requires the process ID and
`deploymentId` from that Beta runtime's `deployment-manifest.json`:

```powershell
pwsh -NoProfile -File .\beta-ui-command.ps1 -Operation ShowLog `
  -ProcessId 12345 -DeploymentId 'hs-script-beta_<deployment-id>'

pwsh -NoProfile -File .\beta-ui-command.ps1 -Operation CaptureWindow `
  -ProcessId 12345 -DeploymentId 'hs-script-beta_<deployment-id>' `
  -OutputPath 'D:\HearthstoneScriptArtifacts\beta-window.png'
```

`ShowLog` brings the identified app window forward and expands its log panel.
`CaptureWindow` returns the whole `hs-script-beta` window as a PNG. The capture
uses the acknowledged HWND, verifies that Windows reports the requested PID as
its owner and that its exact title is `hs-script-beta`, then calls `PrintWindow`.
It does not capture the desktop or Hearthstone window. The output directory
must already exist.

Before writing a request, the script checks the manifest, JAR SHA-256, embedded
build identity, Java process command line, PID, and process start time. The app
repeats channel, PID, deployment, loaded-JAR path, and JAR-hash checks before
acknowledging. Unsupported commands, stale IDs, missing windows, capture
failures, and timeouts return clear errors. The command is installed only by
the checked-in Beta release path.
