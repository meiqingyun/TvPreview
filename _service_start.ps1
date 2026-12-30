# ============================================================
#  Online Viewer - Service launcher with watchdog
#  Runs as resident. Keeps app.py listening on port 8000.
#  Also keeps network watcher alive.
#  Args: -Restart  = only relaunch app.py (no watchdog loop)
# ============================================================
param([switch]$Restart)

# Single instance guard: startup folder and Run key may both launch it
if (-not $Restart) {
    $script:mutexCreated = $false
    $script:mutex = New-Object System.Threading.Mutex($true, "Global\OnlineViewerWatchdog", [ref]$script:mutexCreated)
    if (-not $script:mutexCreated) { exit 0 }
}

$ErrorActionPreference = "SilentlyContinue"
$ROOT    = Split-Path -Parent $MyInvocation.MyCommand.Path
$PY      = Join-Path $ROOT ".venv\Scripts\python.exe"
$LOGDIR  = Join-Path $ROOT "logs"
$LOGFILE = Join-Path $LOGDIR "service.log"
if (-not (Test-Path $LOGDIR)) { New-Item -ItemType Directory -Path $LOGDIR -Force | Out-Null }

function Write-Log([string]$msg) {
    try {
        $ts = Get-Date -Format "yyyy-MM-dd HH:mm:ss"
        Add-Content -Path $LOGFILE -Value "[$ts] $msg" -Encoding UTF8
    } catch {}
}

function Test-Port8000 {
    try { $null = Get-NetTCPConnection -LocalPort 8000 -State Listen -ErrorAction Stop; return $true }
    catch { return $false }
}

function Kill-AppPy {
    # Kill any python.exe running app.py from this project dir
    Get-CimInstance Win32_Process -ErrorAction SilentlyContinue |
        Where-Object { $_.Name -eq "python.exe" -and $_.CommandLine -like "*$ROOT*app.py*" } |
        ForEach-Object { Stop-Process -Id $_.ProcessId -Force -ErrorAction SilentlyContinue }
}

function Kill-Watcher {
    Get-CimInstance Win32_Process -ErrorAction SilentlyContinue |
        Where-Object { $_.Name -match "powershell" -and $_.CommandLine -like "*_network_watcher.ps1*" } |
        ForEach-Object { Stop-Process -Id $_.ProcessId -Force -ErrorAction SilentlyContinue }
}

function Start-App {
    Write-Log "START app.py"
    Start-Process -FilePath $PY -ArgumentList "app.py" `
                  -WorkingDirectory $ROOT -NoNewWindow -PassThru | Out-Null
}

function Start-Watcher {
    Write-Log "START network_watcher.ps1"
    Start-Process -FilePath "powershell.exe" `
                  -ArgumentList "-NoProfile -NonInteractive -WindowStyle Hidden -ExecutionPolicy Bypass -File `"$(Join-Path $ROOT '_network_watcher.ps1')`"" `
                  -WindowStyle Hidden | Out-Null
}

function Test-WatcherAlive {
    $w = Get-CimInstance Win32_Process -ErrorAction SilentlyContinue |
         Where-Object { $_.Name -match "powershell" -and $_.CommandLine -like "*_network_watcher.ps1*" }
    return ($null -ne $w)
}

# ==== INIT ====

# ensure venv
if (-not (Test-Path $PY)) {
    Write-Log "venv missing, creating"
    python -m venv (Join-Path $ROOT ".venv") 2>&1 | Out-Null
}

# ensure deps
$depsOk = Join-Path $ROOT ".venv\.deps_ok"
if (-not (Test-Path $depsOk)) {
    Write-Log "installing deps"
    & $PY -m pip install -r (Join-Path $ROOT "requirements.txt") -i https://pypi.tuna.tsinghua.edu.cn/simple --quiet 2>&1 | Out-Null
    if ($LASTEXITCODE -ne 0) { & $PY -m pip install -r (Join-Path $ROOT "requirements.txt") --quiet 2>&1 | Out-Null }
    if ($LASTEXITCODE -eq 0) { "ok" | Out-File -FilePath $depsOk -Encoding ascii }
}

Write-Log "=== LAUNCH (Restart=$Restart) ==="

# kill stale
Kill-AppPy
if (-not $Restart) { Kill-Watcher }
Start-Sleep -Seconds 2

# initial launch
Start-App
if (-not $Restart) { Start-Watcher }
Start-Sleep -Seconds 6

if (Test-Port8000) { Write-Log "OK port 8000 listening" } else { Write-Log "WARN port 8000 not listening" }

if ($Restart) {
    Write-Log "--restart done, exit"
    return
}

# ==== WATCHDOG LOOP ====
Write-Log "watchdog loop started (15s interval)"
$consecutiveHangs = 0
while ($true) {
    Start-Sleep -Seconds 15

    # --- check port 8000 ---
    if (-not (Test-Port8000)) {
        $consecutiveHangs++
        Write-Log "WATCHDOG: port 8000 down (hang count=$consecutiveHangs), restarting..."
        Kill-AppPy
        Start-Sleep -Seconds 2
        Start-App
        Start-Sleep -Seconds 5
        if (Test-Port8000) {
            Write-Log "WATCHDOG: recovery OK"
            $consecutiveHangs = 0
        } else {
            Write-Log "WATCHDOG: recovery FAILED"
        }
    } else {
        $consecutiveHangs = 0
    }

    # --- check watcher ---
    if (-not (Test-WatcherAlive)) {
        Write-Log "WATCHDOG: watcher down, restarting"
        Kill-Watcher
        Start-Watcher
    }
}
