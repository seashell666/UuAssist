param(
    [int]$Port = 8765,
    [string]$Token = "beike-uu-107",
    [string]$Dir = "C:\ProgramData\UUAssistPower"
)

$ErrorActionPreference = "Stop"
$server = Join-Path $Dir "server.ps1"
if (-not (Test-Path -LiteralPath $server)) {
    throw "server.ps1 not found: $server"
}

$start = (Get-Date).AddMinutes(1).ToString("yyyy-MM-ddTHH:mm:sszzz")
$xmlPath = Join-Path $env:TEMP "uuassist-power-task.xml"
$xml = @"
<?xml version="1.0" encoding="UTF-16"?>
<Task version="1.3" xmlns="http://schemas.microsoft.com/windows/2004/02/mit/task">
  <RegistrationInfo>
    <URI>\UUAssistPowerServer</URI>
  </RegistrationInfo>
  <Principals>
    <Principal id="Author">
      <UserId>S-1-5-18</UserId>
      <RunLevel>HighestAvailable</RunLevel>
    </Principal>
  </Principals>
  <Settings>
    <DisallowStartIfOnBatteries>false</DisallowStartIfOnBatteries>
    <StopIfGoingOnBatteries>false</StopIfGoingOnBatteries>
    <ExecutionTimeLimit>P3650D</ExecutionTimeLimit>
    <MultipleInstancesPolicy>IgnoreNew</MultipleInstancesPolicy>
    <RestartOnFailure>
      <Count>5</Count>
      <Interval>PT1M</Interval>
    </RestartOnFailure>
    <StartWhenAvailable>true</StartWhenAvailable>
    <IdleSettings>
      <Duration>PT10M</Duration>
      <WaitTimeout>PT1H</WaitTimeout>
      <StopOnIdleEnd>false</StopOnIdleEnd>
      <RestartOnIdle>false</RestartOnIdle>
    </IdleSettings>
    <UseUnifiedSchedulingEngine>true</UseUnifiedSchedulingEngine>
  </Settings>
  <Triggers>
    <BootTrigger />
    <TimeTrigger>
      <StartBoundary>$start</StartBoundary>
      <Repetition>
        <Interval>PT1M</Interval>
        <Duration>P3650D</Duration>
        <StopAtDurationEnd>true</StopAtDurationEnd>
      </Repetition>
    </TimeTrigger>
  </Triggers>
  <Actions Context="Author">
    <Exec>
      <Command>powershell.exe</Command>
      <Arguments>-WindowStyle Hidden -ExecutionPolicy Bypass -File "$server" -Port $Port -Token $Token</Arguments>
    </Exec>
  </Actions>
</Task>
"@

# Task Scheduler accepts UTF-16 XML; write it in the same encoding.
Set-Content -LiteralPath $xmlPath -Value $xml -Encoding Unicode

& schtasks.exe /delete /tn "UUAssistPowerServer" /f 2>$null | Out-Null
& schtasks.exe /create /tn "UUAssistPowerServer" /xml $xmlPath /f | Out-Null
if ($LASTEXITCODE -ne 0) {
    throw "schtasks create failed: $LASTEXITCODE"
}

& schtasks.exe /run /tn "UUAssistPowerServer" | Out-Null
if ($LASTEXITCODE -ne 0) {
    throw "schtasks run failed: $LASTEXITCODE"
}

Write-Host "UUAssistPowerServer installed: boot + every minute + restart on failure"
