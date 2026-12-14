<#
HiCar 现场网络取证脚本（完全离线，不需要 AI、不需要外网）

用法：
  1) 只测已知端口：
     powershell -ExecutionPolicy Bypass -File car-net-check.ps1 -Port 39325

  2) 不知道端口，扫描 30000-45000：
     powershell -ExecutionPolicy Bypass -File car-net-check.ps1 -Scan

  3) 改车机 IP（默认 192.168.214.181）：
     powershell -ExecutionPolicy Bypass -File car-net-check.ps1 -CarIp 192.168.214.181 -Port 39325

输出：
  D:\project\HiCar\output\car-net-logs\car-net-<时间戳>.txt
  跑完把 txt 带回家即可。
#>

param(
    [string]$CarIp = "192.168.214.181",
    [int]$Port = 0,
    [string]$OutDir = "D:\project\HiCar\output\car-net-logs",
    [switch]$Scan
)

$ErrorActionPreference = "Continue"

$stamp = Get-Date -Format "yyyyMMdd-HHmmss"
if (-not (Test-Path $OutDir)) { New-Item -ItemType Directory -Path $OutDir -Force | Out-Null }
$log = Join-Path $OutDir "car-net-$stamp.txt"

function W {
    param([string]$Text)
    Add-Content -Path $log -Value $Text -Encoding UTF8
    Write-Host $Text
}

function Section {
    param([string]$Name)
    W ""
    W ("=" * 64)
    W "## $Name"
    W ("=" * 64)
}

function Test-TcpPort {
    param([string]$TargetIp, [int]$TargetPort, [int]$TimeoutMs = 500)
    $client = New-Object System.Net.Sockets.TcpClient
    try {
        $task = $client.ConnectAsync($TargetIp, $TargetPort)
        if ($task.Wait($TimeoutMs) -and $client.Connected) { return $true }
        return $false
    } catch {
        return $false
    } finally {
        try { $client.Close() } catch {}
    }
}

function Scan-Ports {
    param([string]$TargetIp, [int]$StartPort, [int]$EndPort, [int]$BatchSize = 180, [int]$TimeoutMs = 260)
    $open = New-Object System.Collections.ArrayList
    $pending = New-Object System.Collections.ArrayList

    foreach ($p in $StartPort..$EndPort) {
        $c = New-Object System.Net.Sockets.TcpClient
        try {
            $async = $c.BeginConnect($TargetIp, $p, $null, $null)
            [void]$pending.Add([PSCustomObject]@{ Port = $p; Client = $c; Async = $async })
        } catch {
            try { $c.Close() } catch {}
        }

        if ($pending.Count -ge $BatchSize) {
            Start-Sleep -Milliseconds $TimeoutMs
            foreach ($item in $pending) {
                try {
                    if ($item.Async.IsCompleted -and $item.Client.Connected) { [void]$open.Add($item.Port) }
                } catch {}
                try { $item.Client.Close() } catch {}
            }
            $pending.Clear()
        }
    }

    if ($pending.Count -gt 0) {
        Start-Sleep -Milliseconds $TimeoutMs
        foreach ($item in $pending) {
            try {
                if ($item.Async.IsCompleted -and $item.Client.Connected) { [void]$open.Add($item.Port) }
            } catch {}
            try { $item.Client.Close() } catch {}
        }
    }

    return $open
}

W "=============================================================="
W "HiCar 现场网络取证"
W "时间    : $(Get-Date -Format 'yyyy-MM-dd HH:mm:ss')"
W "车机IP  : $CarIp"
W "日志    : $log"
W "=============================================================="

Section "1. 无线接口状态（BSSID / 信道 / 频段 / 速率）"
(netsh wlan show interfaces) 2>&1 | ForEach-Object { W "$_" }

Section "2. 无线连通性探测（是否被判无 Internet）"
(netsh wlan show interfaces | Select-String -Pattern "信号|Signal|状态|State|配置文件|Profile") 2>&1 | ForEach-Object { W "$_" }

Section "3. IP 配置"
(ipconfig /all) 2>&1 | ForEach-Object { W "$_" }

Section "4. IPv4 路由表"
(route print -4) 2>&1 | ForEach-Object { W "$_" }

Section "5. Ping 车机 $CarIp"
(ping -n 4 -w 1000 $CarIp) 2>&1 | ForEach-Object { W "$_" }

Section "6. ARP / 邻居表（找手机真实 IP 与 MAC）"
W "-- Get-NetNeighbor --"
$neigh = Get-NetNeighbor -AddressFamily IPv4 -ErrorAction SilentlyContinue |
    Sort-Object ifIndex, IPAddress |
    Format-Table ifIndex, IPAddress, LinkLayerAddress, State -AutoSize |
    Out-String -Width 200
$neigh | ForEach-Object { W "$_" }

W "-- arp -a（备用）--"
$arpOut = cmd /c arp -a 2>&1
if ($arpOut) {
    $arpOut | ForEach-Object { W "$_" }
} else {
    W "(arp 无输出，以 Get-NetNeighbor 为准)"
}

if ($Port -gt 0) {
    Section "7. 指定端口连通性 $CarIp : $Port"
    $ok = Test-TcpPort -TargetIp $CarIp -TargetPort $Port -TimeoutMs 1500
    if ($ok) {
        $verdict = "OPEN 通 —— 车机端口可达"
    } else {
        $verdict = "CLOSED/TIMEOUT 不通 —— 端口层被拦或手机没走这条链路"
    }
    W "结果: $verdict"
}

if ($Scan) {
    Section "8. 端口扫描 30000-45000（并发，约 20 秒）"
    W "开始扫描，请稍候..."
    $openPorts = Scan-Ports -TargetIp $CarIp -StartPort 30000 -EndPort 45000
    if ($openPorts.Count -eq 0) {
        W "未发现开放端口（可能是端口不在该区间，或车机侧根本不可达）"
    } else {
        foreach ($p in $openPorts) { W "发现开放端口: $p" }
        W ""
        W "可用以下命令复测："
        foreach ($p in $openPorts) { W "  powershell -ExecutionPolicy Bypass -File car-net-check.ps1 -Port $p" }
    }
}

Section "9. 收尾"
W "取证完成，时间: $(Get-Date -Format 'yyyy-MM-dd HH:mm:ss')"
W "日志文件: $log"
W ""
W "把上面这个 txt 文件带回家 / 发回即可，无需联网。"
