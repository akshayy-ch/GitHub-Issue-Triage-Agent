# Windows PowerShell 5.1. Use -Demo or -Run in a dedicated foreground console.
[CmdletBinding(DefaultParameterSetName='Demo')]
param(
    [Parameter(ParameterSetName='Demo')][switch]$Demo,
    [Parameter(Mandatory,ParameterSetName='Run')][switch]$Run,
    [Parameter(Mandatory,ParameterSetName='Run')][ValidatePattern('^[0-9A-Fa-f]{64}$')][string]$JarSha256
)

function Get-M8Alert([string]$Line) {
    if (!$Line.Contains('event=outcome')) { return }
    $pattern = '\AM8\|INFO\|com\.akshay\.triageagent\.approval\.ActionStore\|event=outcome ' +
        'execution=(?<id>[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}) ' +
        'status=(?<state>DEAD_LETTER|RETRY_WAIT|SUCCEEDED) reason=(?<reason>[A-Z_]{1,32}|null) ' +
        'retry=(?<retry>true|false) refunded=(?<refund>true|false)\z'
    if ($Line.Length -gt 1024 -or $Line -cnotmatch $pattern) { return 'LOST' }
    if ($Matches.reason -cnotin 'FATAL','OUTCOME_UNKNOWN') { return }
    if ($Matches.state -cne 'DEAD_LETTER' -or $Matches.retry -cne 'false' -or $Matches.refund -cne 'false') {
        return 'LOST'
    }
    $Matches.reason + ' ' + $Matches.id
}

function Show-M8Alert([string]$Event) {
    if ($Event -cmatch '\A(FATAL|OUTCOME_UNKNOWN) ([0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12})\z') {
        if ($Matches[1] -ceq 'FATAL') {
            Write-Host "M8 FATAL | execution $($Matches[2]) | Check account and repository permissions. Review effects before retry." -ForegroundColor White -BackgroundColor DarkRed
        } else {
            Write-Host "M8 OUTCOME_UNKNOWN | execution $($Matches[2]) | Comment may exist. Request read-only reconciliation. Do not repost." -ForegroundColor Black -BackgroundColor Yellow
        }
    } else {
        Write-Host 'M8 MONITOR DEGRADED | Check executor state and audit outcomes independently.' -ForegroundColor White -BackgroundColor DarkRed
    }
}

function Send-M8Alert($State,[string]$Event) {
    if (!$Event -or ($Event -eq 'LOST' -and $State.Degraded)) { return }
    if ($Event -eq 'LOST') { $State.Degraded=$true }
    try { $null = & $State.Notify $Event }
    catch {
        $State.Degraded=$true
        try { [Console]::Error.WriteLine('M8 MONITOR DEGRADED | Notification failed. Check the execution audit.') }
        catch { } # A broken console must not stop the child or disclose the failed message.
    }
}

# Maintain independent, bounded framing across pipe reads. Never parse a tail of an oversized line.
function Add-M8Chunk($State,$Pipe,[string]$Text) {
    $start=0
    while ($start -lt $Text.Length) {
        $end=$Text.IndexOf([char]10,$start)
        $complete=$end -ge 0
        if (!$complete) { $end=$Text.Length }
        if (!$Pipe.Drop) {
            $Pipe.Line += $Text.Substring($start,$end-$start)
            if ($Pipe.Line.Length -gt 1024) {
                $Pipe.Drop=$true
                $Pipe.Line=''
                Send-M8Alert $State LOST
            }
        }
        if ($complete) {
            if (!$Pipe.Drop) {
                $line=$Pipe.Line
                if ($line.EndsWith("`r")) { $line=$line.Substring(0,$line.Length-1) }
                Send-M8Alert $State (Get-M8Alert $line)
            }
            $Pipe.Line=''
            $Pipe.Drop=$false
        }
        $start=$end+1
    }
}

function Invoke-M8MonitoredChild([Diagnostics.ProcessStartInfo]$StartInfo,[scriptblock]$Notify) {
    $state=@{Notify=$Notify;Degraded=$false}
    $StartInfo.UseShellExecute=$false
    $StartInfo.RedirectStandardOutput=$true
    $StartInfo.RedirectStandardError=$true
    # Share the foreground console for Ctrl+C and the JVM shutdown hook.
    $StartInfo.CreateNoWindow=$false
    $child=[Diagnostics.Process]::Start($StartInfo)
    try {
        $pipes=foreach ($reader in $child.StandardOutput,$child.StandardError) {
            $buf=[char[]]::new(4096)
            @{Reader=$reader;Buffer=$buf;Read=$reader.ReadAsync($buf,0,$buf.Length);Line='';Drop=$false}
        }
        while ($pending=@($pipes | Where-Object { $null -ne $_.Read })) {
            $null=[Threading.Tasks.Task]::WaitAny([Threading.Tasks.Task[]]$pending.Read,250)
            foreach ($p in $pending) {
                if (!$p.Read.IsCompleted) { continue }
                try { $count=$p.Read.GetAwaiter().GetResult() }
                catch { Send-M8Alert $state LOST; $count=0 }
                if (!$count) {
                    if ($p.Line.Length -or !$child.WaitForExit(250)) { Send-M8Alert $state LOST }
                    $p.Read=$null
                    continue
                }
                try { Add-M8Chunk $state $p ([string]::new($p.Buffer,0,$count)) }
                catch { $p.Drop=$true; Send-M8Alert $state LOST }
                $p.Read=$p.Reader.ReadAsync($p.Buffer,0,$p.Buffer.Length)
            }
        }
        $child.WaitForExit()
        $child.ExitCode
    } finally {
        # A console interrupt also reaches java.exe. During shutdown keep its
        # pipes draining, even if PowerShell has already cancelled the pipeline.
        if (!$child.HasExited) {
            [Console]::Error.WriteLine('M8 MONITOR STOPPING | Waiting for child exit. Verify the execution audit.')
            while (!$child.WaitForExit(100)) {
                foreach ($p in $pipes) {
                    if ($null -ne $p.Read -and $p.Read.IsCompleted) {
                        $p.Read=$null
                        try { $null=$p.Reader.BaseStream.CopyToAsync([IO.Stream]::Null) }
                        catch { $p.Reader.Dispose() }
                    }
                }
            }
        }
        $child.Dispose()
    }
}

if ($MyInvocation.InvocationName -eq '.') { return }
$ErrorActionPreference='Stop'
try {
    if ($Demo -or !$Run) {
        Write-Host 'M8 SYNTHETIC DEMO | No executor or network'
        foreach ($kind in 'FATAL','OUTCOME_UNKNOWN') {
            $line="M8|INFO|com.akshay.triageagent.approval.ActionStore|event=outcome execution=00000000-0000-4000-8000-000000000001 status=DEAD_LETTER reason=$kind retry=false refunded=false"
            Show-M8Alert (Get-M8Alert $line)
        }
        return
    }
    if ($env:TRIAGE_RUNTIME_ROLE -cne 'executor' -or $env:TRIAGE_EXECUTOR_ENABLED -cne 'true' -or
        !$env:JAVA_HOME -or [Console]::IsOutputRedirected -or [Console]::IsErrorRedirected) { throw 'Preflight' }
    $jar=Join-Path $PSScriptRoot '..\target\github-issue-triage-agent-0.0.1-SNAPSHOT.jar'
    if ((Get-FileHash -LiteralPath $jar -Algorithm SHA256).Hash -ne $JarSha256) { throw 'Build' }
    $start=[Diagnostics.ProcessStartInfo]::new()
    $start.FileName=Join-Path $env:JAVA_HOME 'bin\java.exe'
    $start.Arguments='-jar "'+$jar+'" --spring.output.ansi.enabled=never --logging.level.com.akshay.triageagent.approval.ActionStore=INFO --logging.pattern.console=M8|%level|%logger|%msg%n'
    Write-Host 'M8 LOCAL MONITOR ARMED | Stay present. Ctrl+C stops the foreground executor.'
    $code=Invoke-M8MonitoredChild $start { param($eventText) Show-M8Alert $eventText }
    Write-Host "M8 MONITOR ENDED | Child exit $code. Verify the execution audit."
    exit $code
} catch {
    [Console]::Error.WriteLine('M8 MONITOR UNAVAILABLE | Verify executor state independently before any restart.')
    exit 1
}
