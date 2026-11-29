# UU远程助手 · 电脑电源小服务
# 作用：让手机桌面上的 1x1 组件能直接「关机 / 重启 / 唤醒」这台电脑。
# 只监听局域网，必须带正确口令才会执行，口令在文件末尾。
#
# 安装：右键「安装-电源服务.bat」→ 以管理员身份运行（只需一次）
# 卸载：右键「卸载-电源服务.bat」→ 以管理员身份运行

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
    $nics = Get-NetAdapter -ErrorAction SilentlyContinue | Where-Object { $_.Status -eq "Up" -and $_.MacAddress }
    foreach ($n in $nics) {
        $mac = ($n.MacAddress -replace "-", ":")
        return $mac
    }
    return $null
}

Write-Log "服务启动 端口=$Port"

$listener = New-Object System.Net.HttpListener
$listener.Prefixes.Add("http://+:$Port/")
try {
    $listener.Start()
} catch {
    Write-Log "监听失败：$($_.Exception.Message)"
    exit 1
}

while ($true) {
    try {
        $ctx = $listener.GetContext()
    } catch {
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
            $body = '{"ok":false,"msg":"口令不对"}'
        }
        elseif ($path -eq "/ping") {
            $body = '{"ok":true,"msg":"我在","host":"' + $env:COMPUTERNAME + '"}'
        }
        elseif ($path -eq "/mac") {
            $mac = Get-MacAddress
            $body = '{"ok":true,"mac":"' + $mac + '"}'
        }
        elseif ($path -eq "/off") {
            Write-Log "收到关机指令 来自 $remote"
            $body = '{"ok":true,"msg":"5 秒后关机"}'
            $status = 200
            $res.StatusCode = $status
            $buf = [System.Text.Encoding]::UTF8.GetBytes($body)
            $res.ContentType = "application/json; charset=utf-8"
            $res.ContentLength64 = $buf.Length
            $res.OutputStream.Write($buf, 0, $buf.Length)
            $res.Close()
            Start-Sleep -Milliseconds 300
            shutdown /s /t 5 /f | Out-Null
            continue
        }
        elseif ($path -eq "/reboot") {
            Write-Log "收到重启指令 来自 $remote"
            $body = '{"ok":true,"msg":"5 秒后重启"}'
            $res.StatusCode = 200
            $buf = [System.Text.Encoding]::UTF8.GetBytes($body)
            $res.ContentType = "application/json; charset=utf-8"
            $res.ContentLength64 = $buf.Length
            $res.OutputStream.Write($buf, 0, $buf.Length)
            $res.Close()
            Start-Sleep -Milliseconds 300
            shutdown /r /t 5 /f | Out-Null
            continue
        }
        elseif ($path -eq "/abort") {
            # 下发关机/重启后的 5 秒缓冲里，手机点「取消」走这里
            Write-Log "收到取消指令 来自 $remote"
            shutdown /a 2>&1 | Out-Null
            $abortCode = $LASTEXITCODE
            if ($abortCode -eq 0) {
                Write-Log "已取消关机/重启"
                $body = '{"ok":true,"msg":"已取消"}'
            } else {
                Write-Log "取消失败 exit=$abortCode（可能已经关机/重启）"
                $body = '{"ok":false,"msg":"没有可取消的关机"}'
            }
        }
        else {
            $status = 404
            $body = '{"ok":false,"msg":"没有这个指令"}'
        }
    }
    catch {
        $status = 500
        $body = '{"ok":false,"msg":"出错"}'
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
