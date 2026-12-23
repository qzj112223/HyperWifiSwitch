param(
    [string]$JdkPath = "",
    [string]$SdkPath = "",
    [string]$XposedApiJar = "",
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

# 1. Resolve JDK
if ([string]::IsNullOrWhiteSpace($JdkPath)) {
    if ($env:JAVA_HOME -and (Test-Path (Join-Path $env:JAVA_HOME "bin\javac.exe"))) {
        $JdkPath = $env:JAVA_HOME
    } else {
        $javacCmd = Get-Command javac.exe -ErrorAction SilentlyContinue
        if ($javacCmd) {
            $JdkPath = Split-Path -Parent (Split-Path -Parent $javacCmd.Source)
        }
    }
}
if ([string]::IsNullOrWhiteSpace($JdkPath) -or -not (Test-Path (Join-Path $JdkPath "bin\javac.exe"))) {
    throw "JDK not found. Set JAVA_HOME or pass -JdkPath <path-to-jdk17>."
}

# 2. Resolve Android SDK
if ([string]::IsNullOrWhiteSpace($SdkPath)) {
    $candidates = @($env:ANDROID_HOME, $env:ANDROID_SDK_ROOT, (Join-Path $env:LOCALAPPDATA "Android\Sdk"))
    foreach ($c in $candidates) {
        if (-not [string]::IsNullOrWhiteSpace($c) -and (Test-Path $c)) {
            $SdkPath = $c
            break
        }
    }
}
if ([string]::IsNullOrWhiteSpace($SdkPath) -or -not (Test-Path $SdkPath)) {
    throw "Android SDK not found. Set ANDROID_HOME or pass -SdkPath <path-to-sdk>."
}

$btRoot = Join-Path $SdkPath "build-tools"
$btDir = Get-ChildItem $btRoot -Directory -ErrorAction SilentlyContinue |
    Sort-Object { try { [version]$_.Name } catch { [version]"0.0" } } -Descending |
    Select-Object -First 1
if (-not $btDir) { throw "No Android build-tools found under $btRoot" }
$bt = $btDir.FullName

$platRoot = Join-Path $SdkPath "platforms"
$androidJar = Get-ChildItem $platRoot -Directory -ErrorAction SilentlyContinue |
    Sort-Object {
        if ($_.Name -match 'android-(\d+)') { [int]$matches[1] } else { 0 }
    } -Descending |
    ForEach-Object { Join-Path $_.FullName "android.jar" } |
    Where-Object { Test-Path $_ } |
    Select-Object -First 1
if (-not $androidJar) { throw "No android.jar found under $platRoot" }

# 3. Resolve Xposed API jar
if ([string]::IsNullOrWhiteSpace($XposedApiJar)) {
    $localApi = Join-Path $proj "libs\api-82.jar"
    if (Test-Path $localApi) {
        $XposedApiJar = $localApi
    } else {
        $XposedApiJar = Join-Path $build "api-82.jar"
        Write-Host "[0/6] Downloading Xposed api-82.jar..."
        & curl.exe -sSL -f -o $XposedApiJar "https://maven.aliyun.com/repository/jcenter/de/robv/android/xposed/api/82/api-82.jar"
        if ($LASTEXITCODE -ne 0) {
            throw "Failed to download api-82.jar. Pass -XposedApiJar <path> manually."
        }
    }
}

# 4. Read versionName from AndroidManifest.xml
[xml]$manifestXml = Get-Content (Join-Path $proj "AndroidManifest.xml") -Encoding UTF8
$versionName = $manifestXml.manifest.GetAttribute("versionName", "http://schemas.android.com/apk/res/android")
if ([string]::IsNullOrWhiteSpace($versionName)) { $versionName = "dev" }

$env:JAVA_HOME = $JdkPath
$env:PATH = "$JdkPath\bin;$bt;$env:PATH"

Write-Host "Using JDK: $JdkPath"
Write-Host "Using build-tools: $bt"
Write-Host "Using platform: $androidJar"
Write-Host "Using Xposed API: $XposedApiJar"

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
    -A "$proj\assets" `
    --auto-add-overlay `
    $compiledRes
if ($LASTEXITCODE -ne 0) { throw "aapt2 link failed" }

Write-Host "[3/6] Compiling Java sources with javac..."
$javaFiles = @(Get-ChildItem -Recurse -Filter "*.java" "$proj\src", $gen | ForEach-Object { $_.FullName })
& "$JdkPath\bin\javac.exe" `
    -encoding UTF-8 `
    -source 1.8 -target 1.8 `
    -classpath "$androidJar;$XposedApiJar" `
    -d $classes `
    $javaFiles
if ($LASTEXITCODE -ne 0) { throw "javac failed" }

Write-Host "[4/6] Dexing classes with d8..."
$classFiles = @(Get-ChildItem -Recurse -Filter "*.class" $classes | ForEach-Object { $_.FullName })
& "$bt\d8.bat" `
    --min-api 28 `
    --lib $androidJar `
    --classpath $XposedApiJar `
    --output $dex `
    $classFiles
if ($LASTEXITCODE -ne 0) { throw "d8 failed" }

Write-Host "[5/6] Packaging classes.dex into APK & zipaligning..."
Add-Type -AssemblyName System.IO.Compression.FileSystem
$zip = [System.IO.Compression.ZipFile]::Open($unalignedApk, [System.IO.Compression.ZipArchiveMode]::Update)
$dexEntry = $zip.CreateEntry("classes.dex", [System.IO.Compression.CompressionLevel]::Optimal)
$inStream = [System.IO.File]::OpenRead((Join-Path $dex "classes.dex"))
$outStream = $dexEntry.Open()
$inStream.CopyTo($outStream)
$outStream.Close()
$inStream.Close()
$zip.Dispose()

$alignedApk = Join-Path $build "unsigned-aligned.apk"
& "$bt\zipalign.exe" -f 4 $unalignedApk $alignedApk
if ($LASTEXITCODE -ne 0) { throw "zipalign failed" }

Write-Host "[6/6] Signing APK..."
if ([string]::IsNullOrWhiteSpace($KeystorePath)) {
    $KeystorePath = Join-Path $build "debug.keystore"
}
if (-not (Test-Path $KeystorePath)) {
    & "$JdkPath\bin\keytool.exe" -genkeypair `
        -keystore $KeystorePath `
        -storepass $KeystorePass -keypass $KeystorePass `
        -alias $KeyAlias `
        -keyalg RSA -keysize 2048 -validity 10000 `
        -dname "CN=HyperWifiSwitch,O=OpenSource,C=CN" | Out-Null
    if ($LASTEXITCODE -ne 0) { throw "keytool failed" }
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
