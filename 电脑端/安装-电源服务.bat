@echo off
chcp 65001 >nul
setlocal
set PORT=8765
set TOKEN=beike-uu-107
set DIR=%ProgramData%\UUAssistPower
set SRC=%~dp0server.ps1

echo ============================================
echo   UU远程助手 - 电脑电源小服务 安装
echo ============================================
echo.

net session >nul 2>&1
if %errorlevel% neq 0 (
  echo [错误] 请右键这个文件，选择"以管理员身份运行"。
  pause
  exit /b 1
)

if not exist "%DIR%" mkdir "%DIR%"
copy /y "%SRC%" "%DIR%\server.ps1" >nul
echo [1/6] 已复制服务脚本到 %DIR%

netsh advfirewall firewall delete rule name="UUAssistPower" >nul 2>&1
netsh advfirewall firewall add rule name="UUAssistPower" dir=in action=allow protocol=TCP localport=%PORT% >nul
echo [2/6] 已放行防火墙 TCP %PORT%

netsh http delete urlacl url=http://+:%PORT%/ >nul 2>&1
netsh http add urlacl url=http://+:%PORT%/ user="Everyone" >nul
echo [3/6] 已登记监听地址

if not exist "%~dp0安装-电源任务.ps1" (
  echo [错误] 缺少 安装-电源任务.ps1，请把整个 电脑端 文件夹一起复制过来。
  pause
  exit /b 1
)
powershell.exe -NoProfile -ExecutionPolicy Bypass -File "%~dp0安装-电源任务.ps1" -Port %PORT% -Token %TOKEN% -Dir "%DIR%"
if errorlevel 1 (
  echo [错误] 计划任务注册失败。
  pause
  exit /b 1
)
echo [4/6] 已注册开机自启 + 每分钟补起 + 失败重试

schtasks /run /tn "UUAssistPowerServer" >nul
echo [5/6] 已启动服务
echo.

timeout /t 3 >nul
powershell -NoProfile -Command "try{ $r=Invoke-WebRequest -Uri 'http://127.0.0.1:%PORT%/ping' -Headers @{'X-Token'='%TOKEN%'} -TimeoutSec 5 -UseBasicParsing; Write-Host ('自检通过: ' + $r.Content) -ForegroundColor Green }catch{ Write-Host ('自检失败: ' + $_.Exception.Message) -ForegroundColor Red }"
echo [6/6] 自检完成

echo.
echo 这台电脑的内网地址：
powershell -NoProfile -Command "Get-NetIPAddress -AddressFamily IPv4 | Where-Object {$_.IPAddress -like '192.168.*'} | ForEach-Object { Write-Host ('  ' + $_.IPAddress) }"
echo.
echo 服务口令：%TOKEN%   端口：%PORT%
echo （手机上绑定这台电脑时，口令填这个）
echo.
echo 日志：%DIR%\server.log
pause
