[CmdletBinding()]
param(
    [Parameter(Mandatory = $true)][string]$RuntimeRoot,
    [Parameter(Mandatory = $true)][string]$OutputZip
)

$ErrorActionPreference = 'Stop'
Add-Type -AssemblyName System.IO.Compression.FileSystem
$runtime = [IO.Path]::GetFullPath($RuntimeRoot).TrimEnd('\')
$output = [IO.Path]::GetFullPath($OutputZip)
$manifestPath = Join-Path $runtime 'deployment-manifest.json'
if (!(Test-Path -LiteralPath $manifestPath -PathType Leaf)) { throw 'Deployment manifest is missing.' }
$manifest = Get-Content -LiteralPath $manifestPath -Raw | ConvertFrom-Json
$contracts = Import-PowerShellDataFile (Join-Path $PSScriptRoot 'Runtime-Contracts.psd1')
foreach ($name in $contracts.RequiredScripts) {
    if (!(Test-Path -LiteralPath (Join-Path $runtime $name) -PathType Leaf)) { throw "Required runtime contract is missing: $name" }
}
$jarPath = Join-Path $runtime ([string]$manifest.appJar)
if (!(Test-Path -LiteralPath $jarPath -PathType Leaf)) { throw 'Manifest-selected application JAR is missing.' }
$jarHash = (Get-FileHash -LiteralPath $jarPath -Algorithm SHA256).Hash.ToLowerInvariant()
if ($jarHash -ne ([string]$manifest.appJarSha256).ToLowerInvariant()) { throw 'Manifest-selected application JAR hash mismatch.' }
foreach ($required in @('config','data','lib','plugin','resources','aot','rollback-backups','log')) {
    if (!(Test-Path -LiteralPath (Join-Path $runtime $required))) { throw "Required portable item is missing: $required" }
}
$stage = Join-Path ([IO.Path]::GetTempPath()) ('hs-portable-beta-' + [guid]::NewGuid().ToString('N'))
New-Item -ItemType Directory -Path $stage | Out-Null
try {
    foreach ($name in @('config','data','lib','plugin','resources','aot','rollback-backups','log')) {
        $source = Join-Path $runtime $name
        $target = Join-Path $stage $name
        New-Item -ItemType Directory -Path $target -Force | Out-Null
        foreach ($directory in Get-ChildItem -LiteralPath $source -Directory -Recurse -Force -ErrorAction Stop) {
            $relativeDirectory = $directory.FullName.Substring($source.Length).TrimStart('\\')
            New-Item -ItemType Directory -Path (Join-Path $target $relativeDirectory) -Force | Out-Null
        }
        # Enumerate files explicitly so junction targets are copied as contents, not as links.
        foreach ($file in Get-ChildItem -LiteralPath $source -File -Recurse -Force -ErrorAction Stop) {
            $relative = $file.FullName.Substring($source.Length).TrimStart('\')
            $destination = Join-Path $target $relative
            New-Item -ItemType Directory -Path (Split-Path -Parent $destination) -Force | Out-Null
            Copy-Item -LiteralPath $file.FullName -Destination $destination
        }
    }
    foreach ($name in (@($contracts.RequiredScripts) + @([string]$manifest.appJar,'hs_cards.db','deployment-manifest.json','strategy-deployment-manifest.json','release-channel.json','logback.xml','hs-script.exe','card-update-util.exe','force-stop.exe','inject-util.exe','install-drive.exe','update.exe','hs-script-beta.ico','LICENSE','LICENSE1'))) {
        $source = Join-Path $runtime $name
        if (Test-Path -LiteralPath $source -PathType Leaf) { Copy-Item -LiteralPath $source -Destination (Join-Path $stage $name) }
    }
    foreach ($databaseBackup in Get-ChildItem -LiteralPath $runtime -File -Filter 'hs_cards.db*' -Force) {
        $target = Join-Path $stage $databaseBackup.Name
        if (!(Test-Path -LiteralPath $target)) { Copy-Item -LiteralPath $databaseBackup.FullName -Destination $target }
    }
    Copy-Item -LiteralPath (Join-Path $PSScriptRoot 'Restore-PortableBeta.ps1') -Destination (Join-Path $stage 'Restore-PortableBeta.ps1')
    Copy-Item -LiteralPath (Join-Path $PSScriptRoot 'PORTABLE-RESTORE.md') -Destination (Join-Path $stage 'PORTABLE-RESTORE.md')
    $settingsPath = Join-Path $stage 'config\script.ini'
    if (Test-Path -LiteralPath $settingsPath) {
        $settings = [IO.File]::ReadAllText($settingsPath)
        $settings = [regex]::Replace($settings,'(?im)^(\s*START_ON_OPEN\s*=\s*)[^\r\n]*','$1false')
        [IO.File]::WriteAllText($settingsPath,$settings,[Text.UTF8Encoding]::new($false))
    }
    $records = @(Get-ChildItem -LiteralPath $stage -File -Recurse | ForEach-Object {
        [pscustomobject]@{ path=$_.FullName.Substring($stage.Length).TrimStart('\').Replace('\','/'); bytes=$_.Length; sha256=(Get-FileHash -LiteralPath $_.FullName -Algorithm SHA256).Hash.ToLowerInvariant() }
    })
    $directories = @(Get-ChildItem -LiteralPath $stage -Directory -Recurse | ForEach-Object { $_.FullName.Substring($stage.Length).TrimStart('\').Replace('\','/') })
    $packageManifest = [ordered]@{ schema=1; sourceChannel=[string]$manifest.releaseChannel; sourceDeploymentId=[string]$manifest.deploymentId; appJar=[string]$manifest.appJar; appJarSha256=$jarHash; sourceRuntimeRoot=$runtime; directories=$directories; entries=$records }
    $packageManifest | ConvertTo-Json -Depth 8 | Set-Content -LiteralPath (Join-Path $stage 'portable-manifest.json') -Encoding UTF8
    $parent = Split-Path -Parent $output
    New-Item -ItemType Directory -Path $parent -Force | Out-Null
    if (Test-Path -LiteralPath $output) { throw "Output already exists: $output" }
    [IO.Compression.ZipFile]::CreateFromDirectory($stage,$output,[IO.Compression.CompressionLevel]::Optimal,$false)
    $archive = [IO.Compression.ZipFile]::Open($output,[IO.Compression.ZipArchiveMode]::Update)
    try {
        foreach ($directory in $directories) {
            $entryName = ([string]$directory).TrimEnd('/') + '/'
            if ($null -eq $archive.GetEntry($entryName)) { [void]$archive.CreateEntry($entryName) }
        }
    } finally { $archive.Dispose() }
    Write-Output ('Created {0} bytes; {1} hashed payload entries; app SHA256 {2}' -f (Get-Item -LiteralPath $output).Length,$records.Count,$jarHash)
}
finally { Remove-Item -LiteralPath $stage -Recurse -Force }
