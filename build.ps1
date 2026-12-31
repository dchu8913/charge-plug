# Manual Android build chain: aapt2 compile/link -> javac -> d8 -> zipalign
# -> apksigner. No Gradle, no downloaded dependencies. Pure Java, no AndroidX.
$ErrorActionPreference = 'Stop'
$Root = Split-Path -Parent $MyInvocation.MyCommand.Path
$Sdk = Join-Path $env:LOCALAPPDATA 'Android\Sdk'
$BuildTools = Join-Path $Sdk 'build-tools\35.0.0'
$AndroidJar = Join-Path $Sdk 'platforms\android-35\android.jar'
$Aapt2 = Join-Path $BuildTools 'aapt2.exe'
$D8 = Join-Path $BuildTools 'd8.bat'
$Zipalign = Join-Path $BuildTools 'zipalign.exe'
$Apksigner = Join-Path $BuildTools 'apksigner.bat'
foreach ($t in @($Aapt2, $D8, $Zipalign, $Apksigner, $AndroidJar)) {
    if (-not (Test-Path $t)) { throw "Missing build tool: $t" }
}
$Build = Join-Path $Root 'build'
$Classes = Join-Path $Build 'classes'
$DexDir = Join-Path $Build 'dex'
$GenDir = Join-Path $Build 'gen'
$Outputs = Join-Path $Root 'outputs'
New-Item -ItemType Directory -Force -Path $Classes, $DexDir, $GenDir, $Outputs | Out-Null
Get-ChildItem $Classes -Recurse -File | Remove-Item -Force
Get-ChildItem $DexDir -File | Remove-Item -Force
Get-ChildItem $GenDir -Recurse -File | Remove-Item -Force

# aapt2 cannot open resource dirs under non-ASCII paths; stage res+manifest
# in an English temp dir for compile/link.
$Stage = Join-Path $env:TEMP 'chargeplug-stage'
if (Test-Path $Stage) { Remove-Item $Stage -Recurse -Force }
New-Item -ItemType Directory -Force $Stage | Out-Null
Copy-Item (Join-Path $Root 'app\res') (Join-Path $Stage 'res') -Recurse
Copy-Item (Join-Path $Root 'app\AndroidManifest.xml') (Join-Path $Stage 'AndroidManifest.xml')

$ResZip = Join-Path $Build 'res.zip'
& $Aapt2 compile --dir (Join-Path $Stage 'res') -o $ResZip
if ($LASTEXITCODE -ne 0) { throw 'aapt2 compile failed' }

$Unsigned = Join-Path $Build 'unsigned.apk'
& $Aapt2 link -o $Unsigned -I $AndroidJar `
    --manifest (Join-Path $Stage 'AndroidManifest.xml') `
    --java $GenDir `
    --min-sdk-version 26 --target-sdk-version 35 `
    --version-code 3 --version-name '1.2' `
    $ResZip
if ($LASTEXITCODE -ne 0) { throw 'aapt2 link failed' }

$Sources = @(Get-ChildItem (Join-Path $Root 'app\src') -Recurse -Filter '*.java' |
    ForEach-Object { $_.FullName })
$Sources += @(Get-ChildItem $GenDir -Recurse -Filter '*.java' |
    ForEach-Object { $_.FullName })
& javac -encoding UTF-8 --release 11 -classpath $AndroidJar -d $Classes $Sources
if ($LASTEXITCODE -ne 0) { throw 'javac failed' }

$ClassFiles = Get-ChildItem $Classes -Recurse -Filter '*.class' |
    ForEach-Object { $_.FullName }
& $D8 --lib $AndroidJar --min-api 26 --output $DexDir $ClassFiles
if ($LASTEXITCODE -ne 0) { throw 'd8 failed' }

& jar uf $Unsigned -C $DexDir classes.dex
if ($LASTEXITCODE -ne 0) { throw 'jar uf failed' }

$Aligned = Join-Path $Build 'aligned.apk'
& $Zipalign -p -f 4 $Unsigned $Aligned
if ($LASTEXITCODE -ne 0) { throw 'zipalign failed' }

$Keystore = Join-Path $Root 'debug.keystore'
if (-not (Test-Path $Keystore)) {
    & keytool -genkeypair -keystore $Keystore -storepass android -keypass android `
        -alias androiddebugkey -keyalg RSA -keysize 2048 -validity 10000 `
        -dname 'CN=Android Debug,O=Android,C=US'
    if ($LASTEXITCODE -ne 0) { throw 'keytool failed' }
}

$Apk = Join-Path $Outputs 'chargeplug-v1.2.apk'
& $Apksigner sign --ks $Keystore --ks-pass pass:android --key-pass pass:android `
    --out $Apk $Aligned
if ($LASTEXITCODE -ne 0) { throw 'apksigner failed' }
& $Apksigner verify --verbose $Apk
if ($LASTEXITCODE -ne 0) { throw 'apksigner verify failed' }
$info = Get-Item $Apk
Write-Host "APK built: $($info.FullName) ($($info.Length) bytes)"
