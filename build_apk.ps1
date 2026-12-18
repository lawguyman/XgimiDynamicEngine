$ErrorActionPreference = "Stop"

$ProjDir = "c:\Users\Steven\Downloads\hisense_pq_apks\XgimiDynamicEngine"
$OutApk  = "c:\Users\Steven\Downloads\hisense_pq_apks\XgimiDynamicEngine-v1.5.1.apk"
$SdkDir  = "C:\Users\Steven\AppData\Local\Android\Sdk"
$BtDir   = "$SdkDir\build-tools\32.0.0"
$AndroidJar = "$SdkDir\platforms\android-32\android.jar"
$JdkDir  = "C:\Users\Steven\.gemini\antigravity\brain\837f675b-e686-46df-9fda-fc16e0c5f553\scratch\jdk17"

$env:JAVA_HOME = $JdkDir
$env:PATH = "$JdkDir\bin;$env:PATH"

$BuildDir = "$ProjDir\build"
if (Test-Path $BuildDir) { Remove-Item -Recurse -Force $BuildDir }
New-Item -ItemType Directory -Force -Path "$BuildDir\gen","$BuildDir\classes","$BuildDir\dex" | Out-Null

Write-Host "[1/6] Compiling resources with aapt2..."
& "$BtDir\aapt2.exe" compile --dir "$ProjDir\res" -o "$BuildDir\res.zip"
if ($LASTEXITCODE -ne 0) { throw "aapt2 compile failed" }

Write-Host "[2/6] Linking APK and generating R.java..."
& "$BtDir\aapt2.exe" link `
    -I "$AndroidJar" `
    --manifest "$ProjDir\AndroidManifest.xml" `
    -o "$BuildDir\base.apk" `
    --java "$BuildDir\gen" `
    "$BuildDir\res.zip"
if ($LASTEXITCODE -ne 0) { throw "aapt2 link failed" }

Write-Host "[3/6] Compiling Java sources..."
$JavaFiles = @(Get-ChildItem -Path "$BuildDir\gen","$ProjDir\src" -Filter "*.java" -Recurse | ForEach-Object { $_.FullName })
& "$JdkDir\bin\javac.exe" -source 11 -target 11 -encoding UTF-8 `
    -cp "$AndroidJar" `
    -d "$BuildDir\classes" `
    @JavaFiles
if ($LASTEXITCODE -ne 0) { throw "javac failed" }

Write-Host "[4/6] Dexing bytecode with d8..."
$ClassFiles = @(Get-ChildItem -Path "$BuildDir\classes" -Filter "*.class" -Recurse | ForEach-Object { $_.FullName })
& "$JdkDir\bin\java.exe" -Xmx1024M -cp "$BtDir\lib\d8.jar" com.android.tools.r8.D8 --min-api 26 --lib "$AndroidJar" --output "$BuildDir\dex" @ClassFiles
if ($LASTEXITCODE -ne 0) { throw "d8 failed" }

Write-Host "[5/6] Packaging classes.dex and aligning APK..."
Copy-Item "$BuildDir\base.apk" "$BuildDir\unaligned.apk" -Force
python -c "import zipfile; z=zipfile.ZipFile(r'$BuildDir\unaligned.apk','a',zipfile.ZIP_DEFLATED); z.write(r'$BuildDir\dex\classes.dex','classes.dex'); z.close()"
if ($LASTEXITCODE -ne 0) { throw "zip classes.dex failed" }

& "$BtDir\zipalign.exe" -f -p 4 "$BuildDir\unaligned.apk" "$BuildDir\aligned.apk"
if ($LASTEXITCODE -ne 0) { throw "zipalign failed" }

Write-Host "[6/6] Signing APK with apksigner..."
$Keystore = "$ProjDir\xgimi-dynamic-engine.jks"
if (!(Test-Path $Keystore)) {
    & "$JdkDir\bin\keytool.exe" -genkeypair -v `
        -keystore "$Keystore" `
        -alias xgimi_dyn `
        -keyalg RSA -keysize 2048 -validity 10000 `
        -storepass xgimi123 -keypass xgimi123 `
        -dname "CN=XgimiDynamicEngine, OU=Projector, O=Local, C=US"
    if ($LASTEXITCODE -ne 0) { throw "keytool failed" }
}

& "$JdkDir\bin\java.exe" -cp "$BtDir\lib\apksigner.jar" com.android.apksigner.ApkSignerTool sign `
    --v1-signing-enabled true `
    --v2-signing-enabled true `
    --v3-signing-enabled true `
    --ks "$Keystore" `
    --ks-key-alias xgimi_dyn `
    --ks-pass pass:xgimi123 `
    --key-pass pass:xgimi123 `
    --out "$OutApk" `
    "$BuildDir\aligned.apk"
if ($LASTEXITCODE -ne 0) { throw "apksigner sign failed" }

& "$JdkDir\bin\java.exe" -cp "$BtDir\lib\apksigner.jar" com.android.apksigner.ApkSignerTool verify --verbose "$OutApk"
if ($LASTEXITCODE -ne 0) { throw "apksigner verify failed" }

& "$BtDir\aapt2.exe" dump badging "$OutApk" | Select-Object -First 20
Write-Host "BUILD SUCCESS: $OutApk"
