# UU远程助手 · 电脑电源服务 一键安装（在受控电脑上用管理员 PowerShell 跑）
# 用法：iwr http://192.168.0.105:8000/i.ps1 -OutFile $env:TEMP\i.ps1; & $env:TEMP\i.ps1

$ErrorActionPreference = 'Continue'
$adm = ([Security.Principal.WindowsPrincipal][Security.Principal.WindowsIdentity]::GetCurrent()).IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)
if (-not $adm) {
    Write-Host '!! 需要管理员权限：请开「管理员 PowerShell」再跑一次' -ForegroundColor Red
    exit 1
}

$dir = 'C:\ProgramData\UUAssistPower'
if (-not (Test-Path $dir)) { New-Item -ItemType Directory -Path $dir -Force | Out-Null }

$server = @'
# UU远程助手 · 电脑电源小服务（手机组件调用：关机 / 重启 / 唤醒 / 取 MAC）
param(
    [string]$Port = "8765",
    [string]$Token = "beike-uu-107"
)

$ErrorActionPreference = "Stop"
$LogDir = "$env:ProgramData\UUAssistPower"
$LogFile = Join-Path $LogDir "server.log"
if (-not (Test-Path $LogDir)) { New-Item -ItemType Directory -Path $LogDir | Out-Null }

function Write-Log([string]$msg) {
    $line = "$(Get-Date -Format 'yyyy-MM-dd HH:mm:ss')  $msg"
    Add-Content -Path $LogFile -Value $line -Encoding UTF8
}

function Get-MacAddress {
    $nics = Get-NetAdapter -ErrorAction SilentlyContinue | Where-Object { $_.MacAddress -and $_.Status -eq "Up" }
    foreach ($n in $nics) {
        if ($n.MacAddress -match '^00:00:00') { continue }
        return ($n.MacAddress -replace "-", ":")
    }
    $any = Get-NetAdapter -ErrorAction SilentlyContinue | Where-Object { $_.MacAddress } | Select-Object -First 1
    if ($any) { return ($any.MacAddress -replace "-", ":") }
    return $null
}

Write-Log "服务启动 端口=$Port"

$listener = New-Object System.Net.HttpListener
$listener.Prefixes.Add("http://+:$Port/")
try { $listener.Start() } catch {
    Write-Log "监听失败：$($_.Exception.Message)"
    exit 1
}
Write-Log "监听成功"

while ($true) {
    try { $ctx = $listener.GetContext() } catch {
        Write-Log "接受连接失败：$($_.Exception.Message)"
        Start-Sleep -Seconds 1
        continue
    }

    $req = $ctx.Request
    $res = $ctx.Response
    $path = $req.Url.AbsolutePath.TrimEnd('/').ToLower()
    $remote = $req.RemoteEndPoint.Address.ToString()
    $token = $req.Headers["X-Token"]
    $status = 200
    $body = ""

    try {
        if ($token -ne $Token) {
            $status = 403
            $body = '{"ok":false,"msg":"bad token"}'
            Write-Log "口令不对 来自 $remote"
        }
        elseif ($path -eq "/ping") {
            $body = '{"ok":true,"msg":"i am here","host":"' + $env:COMPUTERNAME + '"}'
        }
        elseif ($path -eq "/mac") {
            $mac = Get-MacAddress
            $body = '{"ok":true,"mac":"' + $mac + '"}'
        }
        elseif ($path -eq "/off" -or $path -eq "/reboot") {
            $mode = if ($path -eq "/off") { "/s" } else { "/r" }
            Write-Log "收到 $path 来自 $remote"
            $body = '{"ok":true,"msg":"5 seconds"}'
            $res.StatusCode = 200
            $buf = [System.Text.Encoding]::UTF8.GetBytes($body)
            $res.ContentType = "application/json; charset=utf-8"
            $res.ContentLength64 = $buf.Length
            $res.OutputStream.Write($buf, 0, $buf.Length)
            $res.Close()
            Start-Sleep -Milliseconds 300
            & shutdown.exe $mode /t 5 /f
            continue
        }
        else {
            $status = 404
            $body = '{"ok":false,"msg":"unknown"}'
        }
    } catch {
        $status = 500
        $body = '{"ok":false,"msg":"error"}'
        Write-Log "处理出错：$($_.Exception.Message)"
    }

    try {
        $res.StatusCode = $status
        $buf = [System.Text.Encoding]::UTF8.GetBytes($body)
        $res.ContentType = "application/json; charset=utf-8"
        $res.ContentLength64 = $buf.Length
        $res.OutputStream.Write($buf, 0, $buf.Length)
        $res.Close()
    } catch { }
}
'@

Set-Content -Path "$dir\server.ps1" -Value $server -Encoding UTF8
Write-Host "[1/5] server.ps1 已写入 $dir"

netsh advfirewall firewall delete rule name="UUAssistPower-8765" 2>$null | Out-Null
netsh advfirewall firewall add rule name="UUAssistPower-8765" dir=in action=allow protocol=TCP localport=8765 profile=any | Out-Null
Write-Host "[2/5] 防火墙已放行 TCP 8765"

netsh http delete urlacl url=http://+:8765/ 2>$null | Out-Null
netsh http add urlacl url=http://+:8765/ user=Everyone | Out-Null
Write-Host "[3/5] urlacl 已授权"

$ps = "$env:SystemRoot\System32\WindowsPowerShell\v1.0\powershell.exe"
$start = (Get-Date).AddMinutes(1).ToString("yyyy-MM-ddTHH:mm:sszzz")
$taskXml = @"
<?xml version="1.0" encoding="UTF-16"?>
<Task version="1.3" xmlns="http://schemas.microsoft.com/windows/2004/02/mit/task">
  <RegistrationInfo><URI>\UUAssistPowerServer</URI></RegistrationInfo>
  <Principals><Principal id="Author"><UserId>S-1-5-18</UserId><RunLevel>HighestAvailable</RunLevel></Principal></Principals>
  <Settings>
    <DisallowStartIfOnBatteries>false</DisallowStartIfOnBatteries>
    <StopIfGoingOnBatteries>false</StopIfGoingOnBatteries>
    <ExecutionTimeLimit>P3650D</ExecutionTimeLimit>
    <MultipleInstancesPolicy>IgnoreNew</MultipleInstancesPolicy>
    <RestartOnFailure><Count>5</Count><Interval>PT1M</Interval></RestartOnFailure>
    <StartWhenAvailable>true</StartWhenAvailable>
    <IdleSettings><Duration>PT10M</Duration><WaitTimeout>PT1H</WaitTimeout><StopOnIdleEnd>false</StopOnIdleEnd><RestartOnIdle>false</RestartOnIdle></IdleSettings>
    <UseUnifiedSchedulingEngine>true</UseUnifiedSchedulingEngine>
  </Settings>
  <Triggers>
    <BootTrigger />
    <TimeTrigger><StartBoundary>$start</StartBoundary><Repetition><Interval>PT1M</Interval><Duration>P3650D</Duration><StopAtDurationEnd>true</StopAtDurationEnd></Repetition></TimeTrigger>
  </Triggers>
  <Actions Context="Author"><Exec><Command>$ps</Command><Arguments>-NoProfile -ExecutionPolicy Bypass -WindowStyle Hidden -File "$dir\server.ps1"</Arguments></Exec></Actions>
</Task>
"@
$taskXmlPath = Join-Path $env:TEMP "uuassist-power-task.xml"
Set-Content -Path $taskXmlPath -Value $taskXml -Encoding Unicode
schtasks /delete /tn "UUAssistPowerServer" /f 2>$null | Out-Null
schtasks /create /tn "UUAssistPowerServer" /xml $taskXmlPath /f | Out-Null
Write-Host "[4/5] 开机自启 + 每分钟补起 + 失败重试任务已建"

$already = Get-CimInstance Win32_Process -Filter "Name='powershell.exe'" | Where-Object { $_.CommandLine -like '*UUAssistPower*server.ps1*' }
if (-not $already) {
    Start-Process $ps -ArgumentList @('-NoProfile','-ExecutionPolicy','Bypass','-WindowStyle','Hidden','-File',"$dir\server.ps1") -WindowStyle Hidden
}
Start-Sleep -Seconds 3

try {
    $r = (Invoke-WebRequest 'http://127.0.0.1:8765/ping' -Headers @{'X-Token'='beike-uu-107'} -UseBasicParsing -TimeoutSec 6).Content
    Write-Host "[5/5] 自检通过：$r" -ForegroundColor Green
    Write-Host "MAC: $((Invoke-WebRequest 'http://127.0.0.1:8765/mac' -Headers @{'X-Token'='beike-uu-107'} -UseBasicParsing -TimeoutSec 6).Content)"
    Write-Host "装好了。手机上点组件就能关机/重启/唤醒这台电脑。" -ForegroundColor Green
} catch {
    Write-Host "[5/5] 自检失败：$($_.Exception.Message)" -ForegroundColor Red
    Write-Host "看日志：$dir\server.log" -ForegroundColor Yellow
}
