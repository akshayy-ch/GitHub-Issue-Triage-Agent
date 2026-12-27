param(
    [Parameter(Mandatory)][ValidateSet('Preview','Functional')][string]$Mode,
    [ValidateRange(1024,65535)][int]$Port = 18766,
    [switch]$Offline
)
$ErrorActionPreference = 'Stop'
Push-Location (Join-Path $PSScriptRoot '../..')
try {
    if ($Mode -eq 'Functional') {
        if (!(Get-Command docker -ErrorAction SilentlyContinue)) { throw 'Install/start Docker Desktop with Linux containers and Compose v2.' }
        if (!(Get-Command python -ErrorAction SilentlyContinue)) { throw 'Python 3.10+ is required for Functional.' }
        $action = if ($Offline) { "start-offline" } else { "start" }
        python scripts/demo/functional.py $action
        if ($LASTEXITCODE) { throw 'Functional startup did not complete.' }
        return
    }
    foreach ($tool in 'node','javac','java') {
        if (!(Get-Command $tool -ErrorAction SilentlyContinue)) { throw "Missing $tool. Put Node 22+ and JDK 21 bin on PATH." }
    }
    if ([int]((node --version).TrimStart('v').Split('.')[0]) -lt 22) { throw 'Node 22+ required.' }
    if ((javac -version) -notmatch '^javac 21\.') { throw 'Use a Java 21 JDK on PATH and in JAVA_HOME.' }
    $listener = [Net.Sockets.TcpListener]::new([Net.IPAddress]::Loopback,$Port)
    try { $listener.Start() } catch { throw "Loopback port $Port is occupied. Choose another -Port." } finally { $listener.Stop() }
    $dir = 'build/interview-preview'
    New-Item -ItemType Directory -Force "$dir/pages" | Out-Null
    $lock = [IO.File]::Open((Join-Path $PWD "$dir/launcher.lock"),'OpenOrCreate','Write','None')
    try {
        $options = @('-B','-ntp',"-Dmaven.repo.local=$HOME\.m2\repository")
        if ($Offline) { $options += '-o' }
        # Compile outside the checkout's target tree, which may hold acceptance evidence.
        $work = Join-Path $PWD "$dir/compile-$([guid]::NewGuid().ToString('N'))"
        New-Item -ItemType Directory $work | Out-Null
        Copy-Item pom.xml $work
        Copy-Item src $work -Recurse
        & .\mvnw.cmd @options -f "$work/pom.xml" test-compile org.apache.maven.plugins:maven-dependency-plugin:3.11.0:build-classpath "-Dmdep.outputFile=$work/classpath.txt"
        if ($LASTEXITCODE) { throw 'Preview compilation dependencies unavailable. Populate the wrapper and Maven cache before offline use.' }
        $cp = "$work/target/test-classes;$work/target/classes;" + (Get-Content "$work/classpath.txt" -Raw).Trim()
        & javac -proc:none -encoding UTF-8 -cp $cp -d $dir scripts/demo/Preview.java
        if ($LASTEXITCODE) { throw 'Fixture compilation failed.' }
        & java -cp "$dir;$cp" com.akshay.triageagent.approval.Preview
        if ($LASTEXITCODE) { throw 'Fixture rendering failed.' }
        & node scripts/demo/preview.cjs $Port
        if ($LASTEXITCODE) { throw 'Preview server exited with an error.' }
    } finally { $lock.Dispose() }
} finally { Pop-Location }
