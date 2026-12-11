$ErrorActionPreference = "Stop"

$proj = $PSScriptRoot
$jdkBin = "C:\Users\zyguo\.jdks\jdk-17.0.21.1+2\bin"
$sdk = "$env:LOCALAPPDATA\Android\Sdk"
$androidJar = "$sdk\platforms\android-35\android.jar"
$bt = "$sdk\build-tools\36.0.0"

$env:JAVA_HOME = "C:\Users\zyguo\.jdks\jdk-17.0.21.1+2"
$env:PATH = "$jdkBin;$env:PATH"

$build = "$proj\build"
if (Test-Path $build) { Remove-Item -Recurse -Force $build }
New-Item -ItemType Directory -Force -Path "$build\stubs", "$build\classes", "$build\dex" | Out-Null

Write-Host "[1/6] Compiling resources with aapt2..."
& "$bt\aapt2.exe" compile --dir "$proj\res" -o "$build\res.zip"
if ($LASTEXITCODE -ne 0) { throw "aapt2 compile failed" }
& "$bt\aapt2.exe" link -o "$build\base.apk" --manifest "$proj\AndroidManifest.xml" -I $androidJar "$build\res.zip"
if ($LASTEXITCODE -ne 0) { throw "aapt2 link failed" }

Write-Host "[2/6] Compiling Xposed compile-only stubs..."
$stubFiles = Get-ChildItem "$proj\stubs" -Recurse -Filter "*.java" | ForEach-Object { $_.FullName }
& "$jdkBin\javac.exe" --release 11 -d "$build\stubs" @stubFiles
if ($LASTEXITCODE -ne 0) { throw "javac stubs failed" }

Write-Host "[3/6] Compiling module Java sources..."
Push-Location $proj
try {
    $cp = "$androidJar;build\stubs"
    Write-Host "Classpath: $cp"
    $javaFiles = @(Get-ChildItem "$proj\src" -Recurse -Filter "*.java" | ForEach-Object { $_.FullName })
    & "$jdkBin\javac.exe" -encoding UTF-8 --release 11 -cp $cp -d "build\classes" @javaFiles
    if ($LASTEXITCODE -ne 0) { throw "javac module failed" }
} finally {
    Pop-Location
}

Write-Host "[4/6] Dexing module classes with d8..."
$classFiles = Get-ChildItem "$build\classes" -Recurse -Filter "*.class" | ForEach-Object { $_.FullName }
& "$bt\d8.bat" --min-api 33 --lib $androidJar --output "$build\dex" @classFiles
if ($LASTEXITCODE -ne 0) { throw "d8 failed" }

Write-Host "[5/6] Packaging classes.dex and assets/xposed_init..."
Copy-Item "$build\base.apk" "$build\unaligned.apk" -Force
Add-Type -AssemblyName System.IO.Compression
Add-Type -AssemblyName System.IO.Compression.FileSystem
$zip = [System.IO.Compression.ZipFile]::Open("$build\unaligned.apk", [System.IO.Compression.ZipArchiveMode]::Update)
try {
    [System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile($zip, "$build\dex\classes.dex", "classes.dex", [System.IO.Compression.CompressionLevel]::Optimal) | Out-Null
    [System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile($zip, "$proj\assets\xposed_init", "assets/xposed_init", [System.IO.Compression.CompressionLevel]::Optimal) | Out-Null
} finally {
    $zip.Dispose()
}

Write-Host "[6/6] Zipaligning and signing APK..."
& "$bt\zipalign.exe" -p -f 4 "$build\unaligned.apk" "$build\aligned.apk"

$keystore = "$proj\debug.keystore"
if (-not (Test-Path $keystore)) {
    & "$jdkBin\keytool.exe" -genkeypair -v -keystore $keystore -storepass android -alias androiddebugkey -keypass android -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=Android Debug,O=Android,C=US" | Out-Null
}

$outApk = "$build\CrownTilesRemap.apk"
& "$bt\apksigner.bat" sign --ks $keystore --ks-pass pass:android --key-pass pass:android --out $outApk "$build\aligned.apk"
& "$bt\apksigner.bat" verify --print-certs $outApk
Write-Host "Built APK: $outApk"
