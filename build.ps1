param(
    [string]$JdkPath = "",
    [string]$SdkPath = "",
    [string]$LibXposedDir = "",
    [string]$KeystorePath = "",
    [string]$KeystorePass = "android",
    [string]$KeyAlias = "androiddebugkey"
)
$ErrorActionPreference = "Stop"

$proj = $PSScriptRoot
$build = Join-Path $proj "build"
$gen = Join-Path $build "gen"
$classes = Join-Path $build "classes"
$dex = Join-Path $build "dex"
if (Test-Path $build) { Remove-Item -Recurse -Force $build }
New-Item -ItemType Directory -Force -Path $gen, $classes, $dex | Out-Null

if ([string]::IsNullOrWhiteSpace($JdkPath)) {
    if ($env:JAVA_HOME -and (Test-Path (Join-Path $env:JAVA_HOME "bin\javac.exe"))) {
        $JdkPath = $env:JAVA_HOME
    } else {
        $javacCmd = Get-Command javac.exe -ErrorAction SilentlyContinue
        if ($javacCmd) { $JdkPath = Split-Path -Parent (Split-Path -Parent $javacCmd.Source) }
    }
}
if ([string]::IsNullOrWhiteSpace($JdkPath) -or -not (Test-Path (Join-Path $JdkPath "bin\javac.exe"))) {
    throw "JDK not found. Set JAVA_HOME or pass -JdkPath <path-to-jdk17>."
}

if ([string]::IsNullOrWhiteSpace($SdkPath)) {
    $candidates = @($env:ANDROID_HOME, $env:ANDROID_SDK_ROOT, (Join-Path $env:LOCALAPPDATA "Android\Sdk"))
    foreach ($c in $candidates) {
        if (-not [string]::IsNullOrWhiteSpace($c) -and (Test-Path $c)) { $SdkPath = $c; break }
    }
}
if ([string]::IsNullOrWhiteSpace($SdkPath) -or -not (Test-Path $SdkPath)) {
    throw "Android SDK not found. Set ANDROID_HOME or pass -SdkPath <path-to-sdk>."
}

$btDir = Get-ChildItem (Join-Path $SdkPath "build-tools") -Directory |
    Sort-Object { try { [version]$_.Name } catch { [version]"0.0" } } -Descending |
    Select-Object -First 1
$bt = $btDir.FullName

$androidJar = Get-ChildItem (Join-Path $SdkPath "platforms") -Directory |
    Sort-Object { if ($_.Name -match 'android-(\d+)') { [int]$matches[1] } else { 0 } } -Descending |
    ForEach-Object { Join-Path $_.FullName "android.jar" } |
    Where-Object { Test-Path $_ } |
    Select-Object -First 1

function Ensure-LibXposedJar($artifact, $version, $destJar) {
    if (Test-Path $destJar) { return }
    $tmpDir = Join-Path $build "dl_$artifact"
    New-Item -ItemType Directory -Force -Path $tmpDir | Out-Null
    $zipPath = Join-Path $tmpDir "$artifact.zip"
    $url = "https://repo1.maven.org/maven2/io/github/libxposed/$artifact/$version/$artifact-$version.aar"
    Write-Host "Downloading $url ..."
    Invoke-WebRequest -Uri $url -OutFile $zipPath
    Expand-Archive -Path $zipPath -DestinationPath $tmpDir -Force
    Copy-Item (Join-Path $tmpDir "classes.jar") $destJar -Force
}

if ([string]::IsNullOrWhiteSpace($LibXposedDir)) {
    $LibXposedDir = Join-Path $proj "libs"
}
New-Item -ItemType Directory -Force -Path $LibXposedDir | Out-Null
$apiJar = Join-Path $LibXposedDir "api-101.0.1.jar"
$serviceJar = Join-Path $LibXposedDir "service-101.0.0.jar"
$ifaceJar = Join-Path $LibXposedDir "interface-101.0.0.jar"
Ensure-LibXposedJar "api" "101.0.1" $apiJar
Ensure-LibXposedJar "service" "101.0.0" $serviceJar
Ensure-LibXposedJar "interface" "101.0.0" $ifaceJar

[xml]$manifestXml = Get-Content (Join-Path $proj "AndroidManifest.xml") -Encoding UTF8
$versionName = $manifestXml.manifest.GetAttribute("versionName", "http://schemas.android.com/apk/res/android")
if ([string]::IsNullOrWhiteSpace($versionName)) { $versionName = "dev" }

$env:JAVA_HOME = $JdkPath
$env:PATH = "$JdkPath\bin;$bt;$env:PATH"

Write-Host "[1/6] Compiling resources with aapt2..."
$compiledRes = Join-Path $build "res.zip"
& "$bt\aapt2.exe" compile --dir "$proj\res" -o $compiledRes
if ($LASTEXITCODE -ne 0) { throw "aapt2 compile failed" }

Write-Host "[2/6] Linking resources & generating R.java..."
$unalignedApk = Join-Path $build "unsigned-unaligned.apk"
& "$bt\aapt2.exe" link `
    -o $unalignedApk `
    -I $androidJar `
    --manifest "$proj\AndroidManifest.xml" `
    --java $gen `
    --auto-add-overlay `
    $compiledRes
if ($LASTEXITCODE -ne 0) { throw "aapt2 link failed" }

Write-Host "[3/6] Compiling Java sources with javac..."
$javaFiles = @(Get-ChildItem -Recurse -Filter "*.java" "$proj\src", $gen | ForEach-Object { $_.FullName })
& "$JdkPath\bin\javac.exe" `
    -encoding UTF-8 `
    -source 1.8 -target 1.8 `
    -classpath "$androidJar;$apiJar;$serviceJar;$ifaceJar" `
    -d $classes `
    $javaFiles
if ($LASTEXITCODE -ne 0) { throw "javac failed" }

Write-Host "[4/6] Dexing classes (+ libxposed service & interface) with d8..."
$classFiles = @(Get-ChildItem -Recurse -Filter "*.class" $classes | ForEach-Object { $_.FullName })
& "$bt\d8.bat" `
    --min-api 28 `
    --lib $androidJar `
    --classpath $apiJar `
    --output $dex `
    $classFiles `
    $serviceJar `
    $ifaceJar
if ($LASTEXITCODE -ne 0) { throw "d8 failed" }

Write-Host "[5/6] Packaging classes.dex & META-INF/xposed/* into APK..."
Add-Type -AssemblyName System.IO.Compression.FileSystem
$zip = [System.IO.Compression.ZipFile]::Open($unalignedApk, [System.IO.Compression.ZipArchiveMode]::Update)

function Add-ZipFile($archive, $srcPath, $entryName) {
    $entry = $archive.CreateEntry($entryName, [System.IO.Compression.CompressionLevel]::Optimal)
    $inS = [System.IO.File]::OpenRead($srcPath)
    $outS = $entry.Open()
    $inS.CopyTo($outS)
    $outS.Close()
    $inS.Close()
}

Add-ZipFile $zip (Join-Path $dex "classes.dex") "classes.dex"
$metaDir = Join-Path $proj "META-INF\xposed"
foreach ($f in Get-ChildItem $metaDir -File) {
    Add-ZipFile $zip $f.FullName ("META-INF/xposed/" + $f.Name)
}
$zip.Dispose()

$alignedApk = Join-Path $build "unsigned-aligned.apk"
& "$bt\zipalign.exe" -f 4 $unalignedApk $alignedApk
if ($LASTEXITCODE -ne 0) { throw "zipalign failed" }

Write-Host "[6/6] Signing APK..."
if ([string]::IsNullOrWhiteSpace($KeystorePath)) {
    $KeystorePath = Join-Path $proj "debug.keystore"
}
if (-not (Test-Path $KeystorePath)) {
    & "$JdkPath\bin\keytool.exe" -genkeypair `
        -keystore $KeystorePath `
        -storepass $KeystorePass -keypass $KeystorePass `
        -alias $KeyAlias `
        -keyalg RSA -keysize 2048 -validity 10000 `
        -dname "CN=HyperWifiSwitch,O=OpenSource,C=CN" | Out-Null
}
$outApk = Join-Path $build "HyperWifiSwitch-v$versionName.apk"
& "$bt\apksigner.bat" sign `
    --ks $KeystorePath --ks-pass "pass:$KeystorePass" --key-pass "pass:$KeystorePass" `
    --ks-key-alias $KeyAlias `
    --out $outApk `
    $alignedApk
if ($LASTEXITCODE -ne 0) { throw "apksigner failed" }

Write-Host "BUILD SUCCESS: $outApk"
Get-Item $outApk | Select-Object FullName, Length
