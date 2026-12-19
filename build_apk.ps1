<#
Builds, tests and signs the APK. Paths are found automatically.
The signing key is kept OUTSIDE this folder. Never commit it: updates only install with the same key.
#>
param(
    [string]$SdkDir = "$env:LOCALAPPDATA\Android\Sdk",
    [string]$JdkDir = $env:JAVA_HOME,
    [string]$KeyDir = (Join-Path (Split-Path $PSScriptRoot) 'XgimiDynamicEngine-signing-key-KEEP-PRIVATE')
)
$ErrorActionPreference = 'Stop'
function Assert-Ok([string]$What) { if ($LASTEXITCODE -ne 0) { throw "$What failed" } }

$Version = ([xml](Get-Content "$PSScriptRoot\AndroidManifest.xml" -Raw)).manifest.versionName
$OutApk = "$PSScriptRoot\XgimiDynamicEngine-v$Version.apk"
$Bt = (Get-ChildItem "$SdkDir\build-tools" -Directory | Where-Object { $_.Name -match '^\d+(\.\d+){1,3}$' } | Sort-Object { [version]$_.Name } | Select-Object -Last 1).FullName
$AndroidJar = (Get-ChildItem "$SdkDir\platforms" -Directory | Sort-Object { [int]($_.Name -replace '\D', '') } | Select-Object -Last 1).FullName + '\android.jar'
$Jbin = Join-Path $JdkDir 'bin'
$B = "$PSScriptRoot\build"
if (Test-Path $B) { Remove-Item -Recurse -Force $B }
New-Item -ItemType Directory "$B\gen", "$B\classes", "$B\test", "$B\dex" | Out-Null

Write-Host '[1/6] Resources'
& "$Bt\aapt2.exe" compile --dir "$PSScriptRoot\res" -o "$B\res.zip"; Assert-Ok 'aapt2 compile'
& "$Bt\aapt2.exe" link -I $AndroidJar --manifest "$PSScriptRoot\AndroidManifest.xml" -o "$B\app.apk" --java "$B\gen" "$B\res.zip"; Assert-Ok 'aapt2 link'

Write-Host '[2/6] Java'
$src = @(Get-ChildItem "$B\gen", "$PSScriptRoot\src" -Filter *.java -Recurse | ForEach-Object FullName)
& "$Jbin\javac.exe" -nowarn -source 11 -target 11 -encoding UTF-8 -cp $AndroidJar -d "$B\classes" $src; Assert-Ok 'javac'

Write-Host '[3/6] Unit tests'
$tests = @(Get-ChildItem "$PSScriptRoot\test" -Filter *.java -Recurse | ForEach-Object FullName)
& "$Jbin\javac.exe" -nowarn -encoding UTF-8 -cp "$B\classes;$AndroidJar" -d "$B\test" $tests; Assert-Ok 'test javac'
& "$Jbin\java.exe" -cp "$B\test;$B\classes;$AndroidJar" com.xgimi.dynamicengine.DynamicEngineUnitTests; Assert-Ok 'unit tests'

Write-Host '[4/6] Dex'
& "$Jbin\jar.exe" cf "$B\classes.jar" -C "$B\classes" .; Assert-Ok 'jar'
& "$Jbin\java.exe" -cp "$Bt\lib\d8.jar" com.android.tools.r8.D8 --release --min-api 26 --lib $AndroidJar --output "$B\dex" "$B\classes.jar"; Assert-Ok 'd8'

Write-Host '[5/6] Package'
Push-Location "$B\dex"
try { & "$Bt\aapt.exe" add "$B\app.apk" classes.dex | Out-Null; Assert-Ok 'aapt add' } finally { Pop-Location }
& "$Bt\zipalign.exe" -f -p 4 "$B\app.apk" "$B\aligned.apk"; Assert-Ok 'zipalign'

Write-Host '[6/6] Sign'
$Ks = "$KeyDir\xgimi-dynamic-engine.jks"; $Pw = "$KeyDir\password.txt"
if (-not (Test-Path $Ks)) {
    New-Item -ItemType Directory -Force $KeyDir | Out-Null
    $bytes = New-Object byte[] 24
    $rng = [Security.Cryptography.RandomNumberGenerator]::Create(); $rng.GetBytes($bytes); $rng.Dispose()
    [IO.File]::WriteAllText($Pw, ([BitConverter]::ToString($bytes) -replace '-', ''))
    & "$Jbin\keytool.exe" -genkeypair -keystore $Ks -alias xgimi_dyn -keyalg RSA -keysize 2048 -validity 10000 `
        -storepass:file $Pw -keypass:file $Pw -dname 'CN=XgimiDynamicEngine, OU=Projector, O=Local, C=US'; Assert-Ok 'keytool'
    Write-Host "Created a NEW signing key in $KeyDir. Back it up."
}
$signer = "$Bt\lib\apksigner.jar"
& "$Jbin\java.exe" -jar $signer sign --ks $Ks --ks-key-alias xgimi_dyn --ks-pass "file:$Pw" --out $OutApk "$B\aligned.apk"; Assert-Ok 'apksigner sign'
& "$Jbin\java.exe" -jar $signer verify --print-certs $OutApk; Assert-Ok 'apksigner verify'
Write-Host "BUILD SUCCESS: $OutApk"