# Builds PleShere.apk with only the Android SDK build-tools and a JDK (no Gradle, no downloads).
#   powershell -ExecutionPolicy Bypass -File build.ps1 [-Install]
param([switch]$Install)
$ErrorActionPreference = "Stop"

$root = $PSScriptRoot
$sdk = "$env:LOCALAPPDATA\Android\Sdk"
$bt = "$sdk\build-tools\36.0.0"
$androidJar = "$sdk\platforms\android-36\android.jar"
$jbr = "C:\Program Files\Android\Android Studio\jbr\bin"
$env:JAVA_HOME = Split-Path $jbr
$env:PATH = "$jbr;$env:PATH"

$out = "$root\build\app"
if (Test-Path $out) { Remove-Item -Recurse -Force $out }
New-Item -ItemType Directory -Force "$out\gen", "$out\classes", "$out\dex", "$out\apk" | Out-Null

function Invoke-Tool($exe, [string[]]$toolArgs) {
    & $exe @toolArgs
    if ($LASTEXITCODE -ne 0) { throw "$exe failed ($LASTEXITCODE)" }
}

# aapt2 is strict about a UTF-8 BOM, so normalise the resource XML first.
$utf8 = New-Object System.Text.UTF8Encoding($false)
Get-ChildItem -Recurse "$root\src\app\res", "$root\src\app\AndroidManifest.xml" -Include *.xml | ForEach-Object {
    [IO.File]::WriteAllText($_.FullName, [IO.File]::ReadAllText($_.FullName).TrimStart([char]0xFEFF), $utf8)
}

Write-Host "== resources"
Invoke-Tool "$bt\aapt2.exe" @("compile", "--dir", "$root\src\app\res", "-o", "$out\res.zip")
Invoke-Tool "$bt\aapt2.exe" @("link", "-I", $androidJar, "--manifest", "$root\src\app\AndroidManifest.xml",
    "--min-sdk-version", "34", "--target-sdk-version", "35", "--version-code", "1", "--version-name", "1.0",
    "--java", "$out\gen", "-o", "$out\base.apk", "$out\res.zip")

Write-Host "== java"
$srcs = @(Get-ChildItem -Recurse "$root\src\core\java", "$root\src\app\java", "$out\gen" -Filter *.java | ForEach-Object FullName)
Invoke-Tool "$jbr\javac.exe" (@("-encoding", "UTF-8", "--release", "11", "-nowarn", "-classpath", $androidJar,
    "-d", "$out\classes") + $srcs)

Write-Host "== dex"
Invoke-Tool "$jbr\jar.exe" @("cf", "$out\classes.jar", "-C", "$out\classes", ".")
Invoke-Tool "$bt\d8.bat" @("--release", "--min-api", "34", "--lib", $androidJar, "--output", "$out\dex", "$out\classes.jar")

Write-Host "== package"
Push-Location "$out\apk"
Invoke-Tool "$jbr\jar.exe" @("xf", "$out\base.apk")
Pop-Location
Copy-Item "$out\dex\classes.dex" "$out\apk\classes.dex"
# Stored (uncompressed) zip: resources.arsc must not be compressed for targetSdk >= 30.
Invoke-Tool "$jbr\jar.exe" @("cfM0", "$out\unaligned.apk", "-C", "$out\apk", ".")
Invoke-Tool "$bt\zipalign.exe" @("-f", "-p", "4", "$out\unaligned.apk", "$out\aligned.apk")

$ks = "$env:USERPROFILE\.android\debug.keystore"
Invoke-Tool "$bt\apksigner.bat" @("sign", "--ks", $ks, "--ks-pass", "pass:android", "--key-pass", "pass:android",
    "--ks-key-alias", "androiddebugkey", "--out", "$root\build\PleShere.apk", "$out\aligned.apk")
Invoke-Tool "$bt\apksigner.bat" @("verify", "$root\build\PleShere.apk")
$size = (Get-Item "$root\build\PleShere.apk").Length
Write-Host "== built build\PleShere.apk ($size bytes)"

if ($Install) {
    Write-Host "== install"
    adb install -r "$root\build\PleShere.apk"
    if ($LASTEXITCODE -ne 0) { throw "adb install failed" }
}
