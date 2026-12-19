# Hearthstone Script Beta portable transfer

This migration ZIP contains the manifest-selected Beta build, its `lib`, `plugin`, `resources`, and `aot` runtime files, configuration, user data (including statistics/card databases), all root card-database backup snapshots, rollback backups, and a point-in-time copy of all files visible through the source `log` junction. It also contains restore/verification scripts and a per-file SHA-256 manifest. It excludes old versioned application JAR/ZIP history, debug screenshots, deployment-recovery scratch files, process markers/locks, and active OS shortcuts. Existing configuration backups inside `config` and runtime rollback backups are retained.

The exporter requires the root scripts listed in `Runtime-Contracts.psd1` and stops if any are missing. Run `tools/portable/Runtime-Contracts.Tests.ps1` from the source checkout to compare the list with the release script and verify a synthetic ZIP, including transient-file exclusions. This test does not access the installed runtime or start the application.

## Destination requirements

- Windows 10 22H2 or Windows 11 x64, with permission to write the chosen destination and create user shortcuts.
- Hearthstone installed through Battle.net and signed in on the destination before gameplay is ever requested. This archive does not contain the game client, Battle.net, credentials, or account data.
- Restore also requires `bin\\javaw.exe` beside `bin\\java.exe`, because the generated Windows launcher uses the GUI Java executable.
- Oracle JDK/JRE 25 or newer x64. No Java runtime is bundled; choose its installation home when restoring. The restore validates `bin\java.exe` and its major version and rebases the launcher to that path.
- Native Windows dependencies used by the application (including JavaFX/JNA and vision/OCR native libraries) are included from `lib`/`resources`, but the host still needs compatible Windows graphics, VC runtime/native loader support, and any external OCR/model runtimes not contained in the app payload. The archive cannot certify drivers, antivirus policy, or third-party runtime installation on another PC.

## Extract, verify, restore

1. Extract the ZIP to an empty folder. Do not merge it over another installation.
2. In PowerShell, run passive package verification (no app/game process starts):

   ```powershell
   .\Restore-PortableBeta.ps1 -PackageRoot . -DestinationRoot "$env:LOCALAPPDATA\Hearthstone Script Beta" -JavaHome 'C:\Program Files\Java\jdk-25' -GamePath 'C:\Games\Hearthstone' -PlatformPath "$env:LOCALAPPDATA\Battle.net" -VerifyOnly
   ```

3. Restore to a new, empty destination. Supply the actual Java home and optional machine-local shortcut folders:

   ```powershell
   .\Restore-PortableBeta.ps1 -PackageRoot . -DestinationRoot "$env:LOCALAPPDATA\Hearthstone Script Beta" -JavaHome 'C:\Program Files\Java\jdk-25' -GamePath 'C:\Games\Hearthstone' -PlatformPath "$env:LOCALAPPDATA\Battle.net" -CreateShortcuts -DesktopDirectory ([Environment]::GetFolderPath('Desktop')) -StartMenuDirectory "$env:APPDATA\Microsoft\Windows\Start Menu\Programs" -TaskbarLinkDirectory "$env:APPDATA\Microsoft\Internet Explorer\Quick Launch\User Pinned\TaskBar"
   ```

4. Run `launch-portable.ps1 -PassiveVerify` for an app artifact identity/hash smoke. It reads the embedded `build.info` and checks channel/build timestamp against the deployment manifest without starting a process. `START_ON_OPEN` is forced false in the migrated active config. The generated Desktop/Start Menu/Taskbar-directory links target `wscript.exe` plus the machine-local admin VBS launcher; they pass `-Start` to open the app, while automation remains disabled on app startup. Windows may require manually pinning the Taskbar-directory shortcut. Restore writes `portable-restore-report.json` with the restored path, artifact hash, Java home/version, file counts, and no-app/no-game-start assertions.

The destination folder itself must be named `Hearthstone Script Beta` (the example places it below `%LOCALAPPDATA%`). Restore refuses existing destinations and shortcuts, verifies archive file hashes before copying, and verifies all copied payload hashes before intentional rebasing. It recreates empty directories from the package manifest, rebases source install paths in text settings, sets `GAME_PATH` and `PLATFORM_PATH` to destination-PC paths (blank if omitted), and rebases Java/diagnostic launcher paths. Supply the real Battle.net and Hearthstone locations before gameplay; synthetic-path verification proves substitution only. Restore does not alter the source installation or start Hearthstone/game automation. `.portable-restored-manifest.json` records final restored hashes after rebasing; verify Hearthstone and any external OCR/model prerequisites manually before gameplay.

This archive contains private user configuration, statistics, backups, and historical log content. Store and transfer it accordingly. Never paste config or log contents into a support report.
