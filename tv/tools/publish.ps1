# 发布最新 APK 给电视自更新
#
# 用法：先在 tv 目录构建 :app:assembleDebug，再运行本脚本；电视端应用启动或点「检查更新」时会来拉取。
#   powershell -ExecutionPolicy Bypass -File tools\publish.ps1
#   powershell -ExecutionPolicy Bypass -File tools\publish.ps1 -Notes "本次更新说明"
#
# 版本号只有 build.gradle.kts 一个来源：脚本自动读取 versionCode / versionName 并校验构建出的 APK。
# -VersionCode / -VersionName 仍可传，但必须与 build.gradle.kts 一致，否则直接报错，避免清单和 APK 对不上。
# 电视与开发机需在同一局域网；IP 自动探测 192.168.1.* 段。
param(
    [int]$Port = 8111,
    [int]$VersionCode = 0,
    [string]$VersionName = '',
    [string]$Notes = '',
    [switch]$Once
)

$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$gradleFile = Join-Path $root 'app\build.gradle.kts'
$apk = Join-Path $root 'app\build\outputs\apk\debug\app-debug.apk'
if (-not (Test-Path -LiteralPath $apk)) { throw "APK not found: $apk - build it first (gradle :app:assembleDebug)" }

# ---- 1) 版本唯一来源：build.gradle.kts ----
$gradle = Get-Content -LiteralPath $gradleFile -Raw -Encoding UTF8
if ($gradle -notmatch '(?m)^\s*versionCode\s*=\s*(\d+)') { throw "versionCode not found in $gradleFile" }
$declaredCode = [int]$Matches[1]
if ($gradle -notmatch '(?m)^\s*versionName\s*=\s*"([^"]+)"') { throw "versionName not found in $gradleFile" }
$declaredName = $Matches[1]

if ($VersionCode -le 0) {
    $VersionCode = $declaredCode
} elseif ($VersionCode -ne $declaredCode) {
    throw "VersionCode mismatch: -VersionCode $VersionCode but build.gradle.kts declares $declaredCode. Bump build.gradle.kts, rebuild, then publish without overriding."
}
if ([string]::IsNullOrWhiteSpace($VersionName)) {
    $VersionName = $declaredName
} elseif ($VersionName -ne $declaredName) {
    throw "VersionName mismatch: -VersionName '$VersionName' but build.gradle.kts declares '$declaredName'. Bump build.gradle.kts and rebuild."
}

# ---- 2) 校验构建产物确实是这个版本（output-metadata.json 由 AGP 构建时生成） ----
$metaFile = Join-Path $root 'app\build\outputs\apk\debug\output-metadata.json'
if (-not (Test-Path -LiteralPath $metaFile)) { throw "Build metadata not found: $metaFile - rebuild first" }
$meta = Get-Content -LiteralPath $metaFile -Raw -Encoding UTF8 | ConvertFrom-Json
$built = $meta.elements | Select-Object -First 1
if ($null -eq $built -or [int]$built.versionCode -ne $VersionCode -or [string]$built.versionName -ne $VersionName) {
    throw "Built APK metadata is versionCode=$($built.versionCode) versionName=$($built.versionName), but build.gradle.kts declares $VersionCode / $VersionName. Rebuild first: gradle :app:assembleDebug"
}

# ---- 3) 一次性读入 APK，生成带大小 + SHA-256 的清单 ----
$apkBytes = [System.IO.File]::ReadAllBytes($apk)
$size = $apkBytes.Length
# 用 .NET 直接算 SHA-256：不依赖 Get-FileHash（从 pwsh 7 启动 Windows PowerShell 时可能因 PSModulePath 加载不到）
$hasher = [System.Security.Cryptography.SHA256]::Create()
try { $sha256 = [System.BitConverter]::ToString($hasher.ComputeHash($apkBytes)).Replace('-', '').ToLowerInvariant() }
finally { $hasher.Dispose() }

# 自动探测局域网 IP：优先 192.168.1.*，其次任意已启用的非回环 IPv4
$lanIp = $null
try {
    $ipCandidates = @()
    foreach ($nic in [System.Net.NetworkInformation.NetworkInterface]::GetAllNetworkInterfaces()) {
        if ($nic.OperationalStatus -ne [System.Net.NetworkInformation.OperationalStatus]::Up) { continue }
        if ($nic.NetworkInterfaceType -eq [System.Net.NetworkInformation.NetworkInterfaceType]::Loopback) { continue }
        foreach ($ua in $nic.GetIPProperties().UnicastAddresses) {
            if ($ua.Address.AddressFamily -eq [System.Net.Sockets.AddressFamily]::InterNetwork) {
                $ipCandidates += $ua.Address.IPAddressToString
            }
        }
    }
    $lanIp = $ipCandidates | Where-Object { $_ -like '192.168.1.*' } | Select-Object -First 1
    if (-not $lanIp) { $lanIp = $ipCandidates | Where-Object { $_ -notlike '169.254.*' } | Select-Object -First 1 }
} catch { }
if (-not $lanIp) { $lanIp = '127.0.0.1' }

$manifest = [ordered]@{
    versionCode = $VersionCode
    versionName = $VersionName
    url         = "http://${lanIp}:$Port/hongguotv.apk"
    size        = $size
    sha256      = $sha256
    notes       = $Notes
    publishedAt = (Get-Date).ToString('o')
} | ConvertTo-Json
$manifestBytes = [System.Text.Encoding]::UTF8.GetBytes($manifest)
$healthBytes = [System.Text.Encoding]::UTF8.GetBytes('ok')

$listener = [System.Net.Sockets.TcpListener]::new([System.Net.IPAddress]::Any, $Port)
try {
    $listener.Start()
} catch {
    throw "Cannot listen on port ${Port}: $($_.Exception.Message)"
}
Write-Host "[$(Get-Date -Format 'HH:mm:ss')] publishing versionCode=$VersionCode versionName=$VersionName size=$([math]::Round($size / 1MB, 2))MB sha256=$($sha256.Substring(0, 12)) at http://${lanIp}:${Port}/version.json"
if (-not $Once) { Write-Host 'Ctrl+C to stop' }

function Send-Response($stream, $method, $path) {
    switch -Wildcard ($path) {
        '/version.json'  { $bytes = $manifestBytes; $type = 'application/json; charset=utf-8'; $code = '200 OK' }
        '/hongguotv.apk' { $bytes = $apkBytes; $type = 'application/vnd.android.package-archive'; $code = '200 OK' }
        '/health'        { $bytes = $healthBytes; $type = 'text/plain; charset=utf-8'; $code = '200 OK' }
        default {
            $resp = "HTTP/1.1 404 Not Found`r`nContent-Length: 0`r`nCache-Control: no-store`r`nConnection: close`r`n`r`n"
            $b = [System.Text.Encoding]::ASCII.GetBytes($resp)
            $stream.Write($b, 0, $b.Length)
            $stream.Flush()
            return
        }
    }
    $head = "HTTP/1.1 $code`r`nContent-Type: $type`r`nContent-Length: $($bytes.Length)`r`nCache-Control: no-store`r`nConnection: close`r`n`r`n"
    $hb = [System.Text.Encoding]::ASCII.GetBytes($head)
    $stream.Write($hb, 0, $hb.Length)
    if ($method -ne 'HEAD') { $stream.Write($bytes, 0, $bytes.Length) }
    $stream.Flush()
}

$served = 0
try {
    do {
        $client = $listener.AcceptTcpClient()
        try {
            $stream = $client.GetStream()
            $stream.ReadTimeout = 5000
            $buf = New-Object byte[] 4096
            $read = $stream.Read($buf, 0, $buf.Length)
            if ($read -gt 0) {
                $request = [System.Text.Encoding]::ASCII.GetString($buf, 0, $read)
                $firstLine = ($request -split "`r`n|`n")[0]
                if ($firstLine -match '^(GET|HEAD)\s+([^ ]+)') {
                    $method = $Matches[1]
                    $path = $Matches[2].Split('?')[0]
                    $remote = $client.Client.RemoteEndPoint
                    Write-Host "[$(Get-Date -Format 'HH:mm:ss')] $method $path <- $remote"
                    Send-Response $stream $method $path
                }
            }
            $client.Close()
            $served++
        } catch {
            Write-Warning "request handling failed: $($_.Exception.Message)"
            try { $client.Close() } catch { }
        }
    } while (-not $Once -or $served -lt 1)
} finally {
    $listener.Stop()
    Write-Host "[$(Get-Date -Format 'HH:mm:ss')] publish server stopped"
}
