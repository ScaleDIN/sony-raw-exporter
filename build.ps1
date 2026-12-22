# Builds build\RawExporter.apk without Gradle or Android Studio.
# Needs a JDK on PATH, plus Android build-tools 30.0.2 and the Android 4.1 (API 16) platform:
#   .\build.ps1 -BuildTools <folder with aapt.exe> -Platform <folder with android.jar>
param(
    [Parameter(Mandatory = $true)] [string] $BuildTools,
    [Parameter(Mandatory = $true)] [string] $Platform
)
$ErrorActionPreference = 'Stop'
Set-Location $PSScriptRoot

function Invoke-Tool {
    param([string] $Exe, [string[]] $Arguments)
    & $Exe @Arguments
    if ($LASTEXITCODE -ne 0) { throw "$Exe failed with exit code $LASTEXITCODE" }
}

$androidJar = Join-Path $Platform 'android.jar'
foreach ($dir in 'build\stubs', 'build\classes', 'build\dex') {
    if (Test-Path $dir) { Remove-Item $dir -Recurse -Force }
    New-Item -ItemType Directory $dir | Out-Null
}

# Sony's classes exist on the camera, so the stubs are compiled separately and left out of the APK.
$stubs = (Get-ChildItem stubs -Recurse -Filter *.java).FullName
$sources = (Get-ChildItem src -Recurse -Filter *.java).FullName
# -parameters: newer JDKs otherwise write unnamed parameter records, which crash this old D8.
$javac = '-parameters', '-encoding', 'UTF-8', '-source', '8', '-target', '8', '-Xlint:-options', '-bootclasspath', $androidJar
Invoke-Tool javac ($javac + @('-d', 'build\stubs') + $stubs)
Invoke-Tool javac ($javac + @('-cp', 'build\stubs', '-d', 'build\classes') + $sources)

$classes = (Get-ChildItem build\classes -Recurse -Filter *.class).FullName
Invoke-Tool java (@('-cp', "$BuildTools\lib\d8.jar", 'com.android.tools.r8.D8', '--release', '--min-api', '10',
    '--lib', $androidJar, '--classpath', 'build\stubs', '--output', 'build\dex') + $classes)

Invoke-Tool "$BuildTools\aapt.exe" @('package', '-f', '-M', 'AndroidManifest.xml', '-S', 'res', '-A', 'assets', '-I', $androidJar, '-F', 'build\unsigned.apk')
Push-Location build\dex
try { Invoke-Tool "$BuildTools\aapt.exe" @('add', '..\unsigned.apk', 'classes.dex') } finally { Pop-Location }
Invoke-Tool "$BuildTools\zipalign.exe" @('-f', '4', 'build\unsigned.apk', 'build\aligned.apk')

# Keep signing.jks: Android only accepts an update signed with the same key.
if (-not (Test-Path signing.jks)) {
    Invoke-Tool keytool @('-genkeypair', '-keystore', 'signing.jks', '-storetype', 'JKS', '-storepass', 'android', '-keypass', 'android',
        '-alias', 'app', '-keyalg', 'RSA', '-keysize', '2048', '-sigalg', 'SHA1withRSA', '-validity', '20000', '-dname', 'CN=RAW Exporter')
}
Invoke-Tool java @('-jar', "$BuildTools\lib\apksigner.jar", 'sign', '--ks', 'signing.jks', '--ks-pass', 'pass:android',
    '--min-sdk-version', '10', '--out', 'build\RawExporter.apk', 'build\aligned.apk')
Invoke-Tool java @('-jar', "$BuildTools\lib\apksigner.jar", 'verify', '--min-sdk-version', '10', 'build\RawExporter.apk')
Write-Output "Built $PSScriptRoot\build\RawExporter.apk"
