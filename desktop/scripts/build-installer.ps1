$ErrorActionPreference = "Stop"

$DesktopDir = Split-Path -Parent $PSScriptRoot
$RepoRoot = Split-Path -Parent $DesktopDir
$VersionProps = Get-Content (Join-Path $RepoRoot "version.properties")
$Major = ($VersionProps | Select-String "^VERSION_MAJOR=").ToString().Split("=")[1].Trim()
$Minor = ($VersionProps | Select-String "^VERSION_MINOR=").ToString().Split("=")[1].Trim()
$Patch = ($VersionProps | Select-String "^VERSION_PATCH=").ToString().Split("=")[1].Trim()
$Version = "$Major.$Minor.$Patch"

$RuntimeVersion = "21"
if ($env:JAVA_HOME) {
    $ReleaseFile = Join-Path $env:JAVA_HOME "release"
    if (Test-Path $ReleaseFile) {
        $Line = Get-Content $ReleaseFile | Select-String "^JAVA_VERSION=" | Select-Object -First 1
        if ($Line) {
            $RuntimeVersion = $Line.ToString().Split("=")[1].Trim().Trim('"')
        }
    }
}

Write-Host "Building Sonara Desktop app image for v$Version..."
Push-Location $DesktopDir
try {
    & (Join-Path $RepoRoot "gradlew.bat") :app:createDistributable --no-configuration-cache --console=plain
    if ($LASTEXITCODE -ne 0) {
        throw "Gradle :app:createDistributable failed with exit code $LASTEXITCODE"
    }
} finally {
    Pop-Location
}

$AppImageRoot = Join-Path $DesktopDir "app\build\compose\binaries\main\app"
$AppImage = Get-ChildItem -Path $AppImageRoot -Directory | Select-Object -First 1
if (-not $AppImage) {
    throw "Could not find Compose Desktop app image under $AppImageRoot"
}

$OutDir = Join-Path $DesktopDir "build\installer"
$StageDir = Join-Path $DesktopDir "build\installer-stage"
Remove-Item -Path $OutDir, $StageDir -Recurse -Force -ErrorAction SilentlyContinue
New-Item -ItemType Directory -Force -Path $OutDir, $StageDir | Out-Null

$SetupCs = Join-Path $DesktopDir "installer\ExhaleSetup.cs"
$Manifest = Join-Path $DesktopDir "installer\app.manifest"
$HallJpg = Join-Path $DesktopDir "installer\doomsday_hall.jpg"
$Icon = Join-Path $DesktopDir "icons\sonara.ico"
if (-not (Test-Path $Icon)) {
    $Icon = Join-Path $DesktopDir "icons\exhale.ico"
}

$VersionCs = Join-Path $StageDir "ProductVersion.cs"
@"
namespace ExhaleSetup
{
    static partial class Product
    {
        public const string Version = "$Version";
        public const string RuntimeVersion = "$RuntimeVersion";
        public const string MpvVersion = "2.x";
    }
}
"@ | Set-Content -Path $VersionCs -Encoding UTF8

# Find Windows built-in C# compiler (.NET Framework 4.8)
$Csc = "C:\Windows\Microsoft.NET\Framework64\v4.0.30319\csc.exe"
if (-not (Test-Path $Csc)) {
    $Csc = "C:\Windows\Microsoft.NET\Framework\v4.0.30319\csc.exe"
}
if (-not (Test-Path $Csc)) {
    throw "csc.exe (.NET Framework 4.x) not found."
}

$WpfDir = "C:\Windows\Microsoft.NET\Framework64\v4.0.30319\WPF"
if (-not (Test-Path $WpfDir)) {
    $WpfDir = "C:\Windows\Microsoft.NET\Framework\v4.0.30319\WPF"
}

$Refs = @(
    "/r:System.dll",
    "/r:System.Core.dll",
    "/r:System.IO.Compression.dll",
    "/r:System.IO.Compression.FileSystem.dll",
    "/r:System.Xaml.dll",
    "/r:$WpfDir\PresentationCore.dll",
    "/r:$WpfDir\PresentationFramework.dll",
    "/r:$WpfDir\WindowsBase.dll"
)

# 1. Build Uninstall Sonara.exe and place it inside the app image
$UninstallerExe = Join-Path $AppImage.FullName "Uninstall Sonara.exe"
Write-Host "Compiling Uninstall Sonara.exe..."
& $Csc /nologo /target:winexe /optimize+ /define:UNINSTALLER `
    "/out:$UninstallerExe" `
    "/win32icon:$Icon" `
    "/win32manifest:$Manifest" `
    "/resource:$HallJpg,doomsday_hall.jpg" `
    $Refs $SetupCs $VersionCs
if ($LASTEXITCODE -ne 0) {
    throw "Failed to compile uninstaller ($LASTEXITCODE)"
}

# 2. Zip app image as payload.zip
$PayloadZip = Join-Path $StageDir "payload.zip"
Write-Host "Packing app image into payload.zip..."
Add-Type -AssemblyName System.IO.Compression.FileSystem
[System.IO.Compression.ZipFile]::CreateFromDirectory($AppImage.FullName, $PayloadZip, [System.IO.Compression.CompressionLevel]::Optimal, $false)

# 3. Compile Sonara-Setup-$Version.exe with embedded payload.zip (same ExhaleSetup.cs design)
$SetupExe = Join-Path $OutDir "Sonara-Setup-$Version.exe"
Write-Host "Compiling $SetupExe..."
& $Csc /nologo /target:winexe /optimize+ `
    "/out:$SetupExe" `
    "/win32icon:$Icon" `
    "/win32manifest:$Manifest" `
    "/resource:$HallJpg,doomsday_hall.jpg" `
    "/resource:$PayloadZip,payload.zip" `
    $Refs $SetupCs $VersionCs
if ($LASTEXITCODE -ne 0) {
    throw "Failed to compile installer ($LASTEXITCODE)"
}

Write-Host "Built installer successfully: $SetupExe"
