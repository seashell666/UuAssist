@echo off
chcp 65001 >nul
setlocal
echo ============================================
echo   UU远程助手 - 电脑电源小服务 卸载
echo ============================================

net session >nul 2>&1
if %errorlevel% neq 0 (
  echo [错误] 请右键这个文件，选择"以管理员身份运行"。
  pause
  exit /b 1
)

schtasks /end /tn "UUAssistPowerServer" >nul 2>&1
schtasks /delete /tn "UUAssistPowerServer" /f >nul 2>&1
echo [1/4] 已停止并删除计划任务

taskkill /f /im powershell.exe /fi "WINDOWTITLE eq UUAssistPower*" >nul 2>&1
powershell -NoProfile -Command "Get-CimInstance Win32_Process | Where-Object { $_.CommandLine -like '*UUAssistPower*server.ps1*' } | ForEach-Object { Stop-Process -Id $_.ProcessId -Force }" >nul 2>&1
echo [2/4] 已结束服务进程

netsh advfirewall firewall delete rule name="UUAssistPower" >nul 2>&1
echo [3/4] 已删除防火墙规则

netsh http delete urlacl url=http://+:8765/ >nul 2>&1
echo [4/4] 已删除监听登记
echo.
echo 已卸载。服务程序目录 %ProgramData%\UUAssistPower 保留，可手动删除。
pause
