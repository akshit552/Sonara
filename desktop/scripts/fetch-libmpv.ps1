$ErrorActionPreference = "Stop"

$Root = Split-Path -Parent $PSScriptRoot
$OutDir = Join-Path $Root "resources\windows"
New-Item -ItemType Directory -Force -Path $OutDir | Out-Null
$DllPath = Join-Path $OutDir "libmpv-2.dll"

if (Test-Path $DllPath) {
    Write-Host "libmpv-2.dll already exists at $DllPath"
    exit 0
}

$Headers = @{ "User-Agent" = "Sonara-Build" }
if ($env:GITHUB_TOKEN) {
    $Headers["Authorization"] = "Bearer $env:GITHUB_TOKEN"
}

Write-Host "Fetching latest mpv-dev-x86_64 release from shinchiro/mpv-winbuild-cmake..."
$Release = Invoke-RestMethod -Uri "https://api.github.com/repos/shinchiro/mpv-winbuild-cmake/releases/latest" -Headers $Headers
$Asset = $Release.assets | Where-Object { $_.name -match "^mpv-dev-x86_64-[0-9]+-git-[0-9a-f]+\.7z$" } | Select-Object -First 1
if (-not $Asset) {
    $Asset = $Release.assets | Where-Object { $_.name -match "^mpv-dev-x86_64-.*\.7z$" -and $_.name -notmatch "v3" } | Select-Object -First 1
}
if (-not $Asset) {
    throw "Could not find mpv-dev-x86_64 .7z asset in latest release."
}

$Tmp = Join-Path $env:TEMP ("libmpv-" + [Guid]::NewGuid().ToString("N"))
New-Item -ItemType Directory -Force -Path $Tmp | Out-Null
try {
    $Archive = Join-Path $Tmp $Asset.name
    Write-Host "Downloading $($Asset.name)..."
    Invoke-WebRequest -Uri $Asset.browser_download_url -OutFile $Archive -Headers $Headers

    $SevenZip = (Get-Command 7z.exe -ErrorAction SilentlyContinue).Source
    if (-not $SevenZip) {
        foreach ($candidate in @(
            "C:\Program Files\7-Zip\7z.exe",
            "C:\Program Files (x86)\7-Zip\7z.exe"
        )) {
            if (Test-Path $candidate) { $SevenZip = $candidate; break }
        }
    }
    if (-not $SevenZip) {
        throw "7z.exe is required to extract $Archive"
    }

    & $SevenZip e $Archive "-o$Tmp" "libmpv-2.dll" -r -y | Out-Null
    $Extracted = Join-Path $Tmp "libmpv-2.dll"
    if (-not (Test-Path $Extracted)) {
        throw "libmpv-2.dll not found inside $($Asset.name)"
    }
    Copy-Item -Path $Extracted -Destination $DllPath -Force
    Write-Host "Saved libmpv-2.dll to $DllPath"
} finally {
    Remove-Item -Path $Tmp -Recurse -Force -ErrorAction SilentlyContinue
}
