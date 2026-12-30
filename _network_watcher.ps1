# ============================================================
#  Online Viewer - Network change watcher
#  Detects LAN IP changes and network up transitions,
#  then triggers service restart.
#  Runs as a background resident, started by _service_start.ps1
# ============================================================

$ErrorActionPreference = "SilentlyContinue"
Set-Location $PSScriptRoot

$logDir  = Join-Path $PSScriptRoot "logs"
$logFile = Join-Path $logDir "network_watcher.log"
if (-not (Test-Path $logDir)) { New-Item -ItemType Directory -Path $logDir -Force | Out-Null }

function Write-Log([string]$Msg) {
    $ts = Get-Date -Format "yyyy-MM-dd HH:mm:ss"
    Add-Content -Path $logFile -Value "[$ts] $Msg" -Encoding UTF8
}

function Get-LocalLanIp {
    # Get current LAN IPv4 via UDP socket connect trick
    try {
        $sock = [System.Net.Sockets.Socket]::new([System.Net.Sockets.AddressFamily]::InterNetwork,
                                                 [System.Net.Sockets.SocketType]::Dgram,
                                                 [System.Net.Sockets.ProtocolType]::Udp)
        $sock.Connect("8.8.8.8", 53)
        $ip = ($sock.LocalEndPoint).Address.ToString()
        $sock.Close()
        return $ip
    } catch {
        # Fallback: pick first non-loopback, non-link-local IPv4
        $ips = Get-NetIPAddress -AddressFamily IPv4 -ErrorAction SilentlyContinue |
               Where-Object { $_.IPAddress -notmatch '^127\.|^169\.254\.' } |
               Select-Object -ExpandProperty IPAddress
        return ($ips | Select-Object -First 1)
    }
}

function Test-NetworkReachable([int]$TimeoutMs = 1500) {
    # Quick ping to check WAN connectivity
    $ok = Test-Connection -ComputerName "8.8.8.8" -Count 1 -TimeoutMs $TimeoutMs -Quiet -ErrorAction SilentlyContinue
    if (-not $ok) { $ok = Test-Connection -ComputerName "114.114.114.114" -Count 1 -TimeoutMs $TimeoutMs -Quiet -ErrorAction SilentlyContinue }
    return $ok
}

function Restart-Service {
    Write-Log ">>> trigger restart"
    & (Join-Path $PSScriptRoot "_service_restart.ps1")
    Write-Log "<<< restart done"
}

# ==== Init ====
$lastIp = Get-LocalLanIp
$lastUp = Test-NetworkReachable
Write-Log "watcher started  init IP=$lastIp  net=$(if($lastUp){'Up'}else{'Down'})"

# ==== Main loop ====
while ($true) {
    Start-Sleep -Seconds 10

    $curIp = Get-LocalLanIp
    $curUp = Test-NetworkReachable

    # Case A: IP changed (WiFi switch / router reconnect / VPN)
    if ($curIp -and $lastIp -and $curIp -ne $lastIp) {
        Write-Log "IP changed  $lastIp -> $curIp"
        Restart-Service
        Start-Sleep -Seconds 5
        $lastIp = Get-LocalLanIp
        $lastUp = Test-NetworkReachable
        continue
    }

    # Case B: network recovered from down to up
    if (-not $lastUp -and $curUp) {
        Write-Log "network recovered  Down -> Up"
        Start-Sleep -Seconds 3
        Restart-Service
        Start-Sleep -Seconds 5
        $lastIp = Get-LocalLanIp
    }

    $lastUp = $curUp
    if ($curIp) { $lastIp = $curIp }
}