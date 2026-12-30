# ============================================================
#  Restart trigger - called by network watcher when IP changes
# ============================================================
& (Join-Path $PSScriptRoot "_service_start.ps1") -Restart
