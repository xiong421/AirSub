@echo off
chcp 65001 >nul
echo 正在请求管理员权限以放行 Windows 防火墙 TCP 8765 端口（用于手机局域网连接 PC 服务端）...
powershell -NoProfile -ExecutionPolicy Bypass -Command "Start-Process powershell -Verb RunAs -ArgumentList '-NoProfile -Command New-NetFirewallRule -DisplayName \"AirSub Subtitle Server 8765\" -Direction Inbound -Protocol TCP -LocalPort 8765 -Action Allow -ErrorAction SilentlyContinue; Write-Host \"已放行 TCP 8765 端口！\" -ForegroundColor Green; Start-Sleep -Seconds 2'"
