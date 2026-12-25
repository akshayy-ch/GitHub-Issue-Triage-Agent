$ErrorActionPreference='Stop'
. (Join-Path $PSScriptRoot 'M8-ExecutorAlert.ps1')

$id='00000000-0000-4000-8000-000000000001'
$fatal="M8|INFO|com.akshay.triageagent.approval.ActionStore|event=outcome execution=$id status=DEAD_LETTER reason=FATAL retry=false refunded=false"
$unknown=$fatal.Replace('FATAL','OUTCOME_UNKNOWN')
function Assert-M8Test([bool]$Condition,[string]$Name) {
    if (!$Condition) { throw "FAILED synthetic check $Name" }
}
$seen=[Collections.Generic.List[string]]::new()
$sink={ param($message) $seen.Add($message) }
$state=@{Notify=$sink;Degraded=$false}
$pipe=@{Line='';Drop=$false}
foreach ($line in $fatal,$fatal,$unknown) {
    foreach ($c in ($line+"`r`n").ToCharArray()) { Add-M8Chunk $state $pipe ([string]$c) }
}
$expected="FATAL $id,FATAL $id,OUTCOME_UNKNOWN $id"
Assert-M8Test (($seen -join ',') -ceq $expected) 'chunking, distinct warnings and same-ID recurrence'
$seen.Clear()
foreach ($other in 'SUCCESS','SUCCEEDED','STALE','RATE_LIMITED','RETRYABLE','ISSUE_UNAVAILABLE') {
    Add-M8Chunk $state $pipe ($fatal.Replace('FATAL',$other)+"`n")
}
Add-M8Chunk $state $pipe ($fatal.Replace('DEAD_LETTER reason=FATAL','SUCCEEDED reason=null')+"`n")
Add-M8Chunk $state $pipe ($fatal.Replace('DEAD_LETTER reason=FATAL retry=false','RETRY_WAIT reason=RATE_LIMITED retry=true')+"`n")
Assert-M8Test ($seen.Count -eq 0) 'unrelated outcomes'
$canary='Authorization: Bearer CANARY provider-response issue-content'
foreach ($bad in @(
    $fatal.Replace($id,'broken'), $fatal.Replace('ActionStore','OtherLogger'),
    $fatal.Replace('DEAD_LETTER','RETRY_WAIT'), $fatal.Replace('retry=false','retry=true'),
    $fatal.Replace('refunded=false','refunded=true'), $fatal.Replace('INFO','DEBUG'),
    "$fatal $canary", "$canary$fatal", "$fatal`r", "$fatal`t", "$fatal$([char]27)",
    $fatal.Substring(0,$fatal.Length-2), ('x'*1100+$fatal)
)) {
    Assert-M8Test ((Get-M8Alert $bad) -ceq 'LOST') 'malformed candidate'
}
Add-M8Chunk $state $pipe ('x'*4096)
Add-M8Chunk $state $pipe ("$fatal`n$unknown`n")
Assert-M8Test (($seen -join ',') -ceq "LOST,OUTCOME_UNKNOWN $id") 'oversize discard and resync'
$display=(& { Show-M8Alert "FATAL $id"; Show-M8Alert "OUTCOME_UNKNOWN $id"; Show-M8Alert $canary } 6>&1 | Out-String -Width 512)
Assert-M8Test ($display.Contains("FATAL | execution $id") -and $display.Contains('read-only reconciliation') -and
    $display.Contains('DEGRADED') -and !$display.Contains('CANARY')) 'safe renderer'
$errors=[IO.StringWriter]::new()
$saved=[Console]::Error
try {
    [Console]::SetError($errors)
    Send-M8Alert @{Notify={throw $canary};Degraded=$false} "FATAL $id"
} finally { [Console]::SetError($saved) }
Assert-M8Test ($errors.ToString().Trim() -ceq 'M8 MONITOR DEGRADED | Notification failed. Check the execution audit.') 'sink failure'

# Exercise both pipes above pipe capacity, including an incomplete record at EOF.
$seen.Clear()
$sample=@"
for (`$i=0; `$i -lt 512; `$i++) {
    [Console]::Out.WriteLine('$canary'*8)
    [Console]::Error.WriteLine('$canary'*8)
}
[Console]::Out.WriteLine('$fatal')
[Console]::Error.WriteLine('$unknown')
[Console]::Out.Write('$fatal')
exit 17
"@
$start=[Diagnostics.ProcessStartInfo]::new()
$start.FileName=(Get-Process -Id $PID).Path
$start.Arguments='-NoProfile -NonInteractive -EncodedCommand '+[Convert]::ToBase64String([Text.Encoding]::Unicode.GetBytes($sample))
$exitCode=Invoke-M8MonitoredChild $start $sink
Assert-M8Test ($exitCode -eq 17 -and $seen.Count -eq 3 -and $seen.Contains('LOST') -and
    $seen.Contains("FATAL $id") -and $seen.Contains("OUTCOME_UNKNOWN $id")) 'two pipes, EOF, nonzero exit'
$sample="[Console]::Out.WriteLine('$fatal'); [Console]::Error.WriteLine('$canary'); exit 0"
$start.Arguments='-NoProfile -NonInteractive -EncodedCommand '+[Convert]::ToBase64String([Text.Encoding]::Unicode.GetBytes($sample))
$transcript=(& {
    $status=Invoke-M8MonitoredChild $start { param($notice) Show-M8Alert $notice }
    Assert-M8Test ($status -eq 0) 'normal child exit'
} 6>&1 | Out-String -Width 512)
Assert-M8Test ($transcript.Contains("FATAL | execution $id") -and !$transcript.Contains('CANARY') -and
    !$transcript.Contains('event=outcome') -and !$transcript.Contains('DEGRADED')) 'normal delivery without raw lines'
Write-Host 'PASS | synthetic parser, safe display, sink failure, bounded dual streams and child exit'
