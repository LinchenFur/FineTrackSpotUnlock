param(
    [string]$SdkRoot = $env:ANDROID_HOME,
    [string]$XposedApiJar = $env:XPOSED_API_JAR
)

$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot

if (-not $SdkRoot) {
    $SdkRoot = 'D:\DevEnv\Android\Sdk'
}
if (-not $XposedApiJar) {
    $candidate = Join-Path $env:TEMP 'xposed-api-82.jar'
    if (Test-Path $candidate) {
        $XposedApiJar = $candidate
    } else {
        throw "Xposed API jar not found. Pass -XposedApiJar or set XPOSED_API_JAR."
    }
}

$manifest = [xml](Get-Content -Encoding UTF8 (Join-Path $root 'AndroidManifest.xml'))
$verName = $manifest.manifest.versionName
$androidJar = Get-ChildItem (Join-Path $SdkRoot 'platforms\android-*\android.jar') | Sort-Object FullName -Descending | Select-Object -First 1 -ExpandProperty FullName
$btDir = Get-ChildItem (Join-Path $SdkRoot 'build-tools\*') | Sort-Object Name -Descending | Select-Object -First 1 -ExpandProperty FullName
if (-not $androidJar -or -not $btDir) {
    throw "Android SDK platform or build-tools not found under $SdkRoot"
}

$buildDir = Join-Path $root 'build'
$distDir = Join-Path $root 'dist'
$ksPath = Join-Path $buildDir 'spotunlock.keystore'

New-Item -ItemType Directory -Force $buildDir, $distDir, (Join-Path $buildDir 'classes'), (Join-Path $buildDir 'compiled'), (Join-Path $buildDir 'dex'), (Join-Path $buildDir 'gen') | Out-Null
Remove-Item -Recurse -Force (Join-Path $buildDir 'classes\*'), (Join-Path $buildDir 'compiled\*'), (Join-Path $buildDir 'dex\*'), (Join-Path $buildDir 'gen\*') -ErrorAction SilentlyContinue

if (-not (Test-Path $ksPath)) {
    & keytool -genkeypair -v -keystore $ksPath -storetype PKCS12 -alias spotunlock -keyalg RSA -keysize 2048 -validity 10000 -storepass android -keypass android -dname "CN=FineTrack Spot Unlock, O=Local, C=CN"
}

& javac --release 8 -encoding UTF-8 -cp "$androidJar;$XposedApiJar" -d (Join-Path $buildDir 'classes') (Join-Path $root 'src\dev\local\spotunlock\SpotUnlock.java')

$classFiles = Get-ChildItem -Recurse -Filter '*.class' (Join-Path $buildDir 'classes') | ForEach-Object { $_.FullName }
& (Join-Path $btDir 'd8.bat') --release --min-api 26 --lib $androidJar --output (Join-Path $buildDir 'dex') @classFiles

& (Join-Path $btDir 'aapt2.exe') compile --dir (Join-Path $root 'res') -o (Join-Path $buildDir 'compiled\res.zip')
& (Join-Path $btDir 'aapt2.exe') link -I $androidJar --manifest (Join-Path $root 'AndroidManifest.xml') -A (Join-Path $root 'assets') -o (Join-Path $buildDir 'unsigned.apk') (Join-Path $buildDir 'compiled\res.zip') --auto-add-overlay

Push-Location (Join-Path $buildDir 'dex')
try {
    & jar uf (Join-Path $buildDir 'unsigned.apk') classes.dex
} finally {
    Pop-Location
}

& (Join-Path $btDir 'zipalign.exe') -f 4 (Join-Path $buildDir 'unsigned.apk') (Join-Path $buildDir 'aligned.apk')

$apkOut = Join-Path $buildDir "FineTrackSpotUnlock-v$verName.apk"
& (Join-Path $btDir 'apksigner.bat') sign --ks $ksPath --ks-key-alias spotunlock --ks-pass pass:android --key-pass pass:android --out $apkOut (Join-Path $buildDir 'aligned.apk')
& (Join-Path $btDir 'apksigner.bat') verify --print-certs $apkOut

Copy-Item -Force $apkOut (Join-Path $root 'ksu\FineTrackSpotUnlock.apk')

# Normalize shell scripts and module.prop to LF and package KSU zip with forward slashes.
$zipOut = Join-Path $distDir "FineTrackSpotUnlock-KSU-v$verName.zip"
$ksuDir = Join-Path $root 'ksu'
python -c @"
import os, zipfile
ksu = r'$ksuDir'
out = r'$zipOut'
for rel in ('module.prop', 'post-fs-data.sh', 'service.sh'):
    p = os.path.join(ksu, rel)
    if os.path.exists(p):
        data = open(p, 'rb').read().replace(b'\r\n', b'\n')
        open(p, 'wb').write(data)
with zipfile.ZipFile(out, 'w', compression=zipfile.ZIP_DEFLATED) as z:
    for r, _, files in os.walk(ksu):
        for fn in sorted(files):
            full = os.path.join(r, fn)
            arc = os.path.relpath(full, ksu).replace(os.sep, '/')
            z.write(full, arc)
print('Built KSU module:', out)
"@
