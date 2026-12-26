#Requires -Version 7.4
# Windows, JDK 21, populated offline Gradle caches, Python 3.12+, Node 22.
param(
    [Parameter(Mandatory)][string]$ServerRef,
    [Parameter(Mandatory)][string]$ClientRef,
    [Parameter(Mandatory)][ValidateSet('classic','omni')][string]$Backend,
    [Parameter(Mandatory)][ValidateSet('smoke','pool','compat','load','ledger')][string]$Suite,
    [Parameter(Mandatory)][string]$Out,
    [string[]]$Cases
)
$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $true
$Backend = $Backend.ToLowerInvariant()
$Suite = $Suite.ToLowerInvariant()
$available = switch ($Suite) {
    compat { 'WAIT-01','TURN-02','WIRE-05' }
    smoke { 'WAIT-01','TURN-02','WAIT-07','IO-01','IO-06' }
    load { 'IO-04','IO-06','WAIT-07','IO-07' }
    ledger { 'BASE-01','IO-08' }
    pool { if ($Backend -ne 'classic') { throw 'Unsupported pool backend' }; 'ML-01' }
    default { throw "Unsupported suite $Suite" }
}
if ($PSBoundParameters.ContainsKey('Cases')) {
    $Cases = @($Cases -split ',' | Select-Object -Unique)
    if (!$Cases.Count) { throw 'Empty Cases' }
    foreach ($id in $Cases) {
        if ($id -cnotin $available) { throw "Unsupported case $id for $Suite" }
    }
} else { $Cases = $available }

$repo = Resolve-Path "$PSScriptRoot/../../.."
function Resolve-Commit([string]$ref) {
    git -C $repo rev-parse --verify --end-of-options "$ref^{commit}"
}
$server = Resolve-Commit $ServerRef
$client = Resolve-Commit $ClientRef
$dest = [IO.Path]::GetFullPath($Out, $PWD.Path)
if (Test-Path -LiteralPath $dest) {
    if (Get-ChildItem -LiteralPath $dest -Force) { throw 'Use an empty evidence directory' }
} else { New-Item -ItemType Directory -Path $dest | Out-Null }
@{server=$server;client=$client;backend=$Backend;suite=$Suite;cases=$Cases} |
    ConvertTo-Json | Set-Content "$dest/run.json"
if ($Suite -eq 'load') {
    if ($server -ne $client -or $server -ne (Resolve-Commit HEAD)) { throw 'load requires same candidate HEAD' }
    if ($dest.StartsWith("$repo\",[StringComparison]::OrdinalIgnoreCase)) { throw 'Store dumps outside the checkout' }
    Copy-Item "$PSScriptRoot/load-profile.json" $dest
}
$work = Join-Path $env:TEMP ("av-" + [guid]::NewGuid().ToString('N').Substring(0,10))
New-Item -ItemType Directory -Path $work | Out-Null
Write-Host "$server / $client $Backend $Suite -> $dest"
$oldJava, $oldSdk, $oldPath = $env:JAVA_HOME, $env:ANDROID_HOME, $env:Path
$code = 2
Push-Location $work
try {
    $env:JAVA_HOME ??= "$HOME/.jdks/openjdk-21.0.2"
    $env:ANDROID_HOME ??= "$env:LOCALAPPDATA/Android/Sdk"
    $env:Path = "$env:JAVA_HOME/bin;$env:Path"
    $base = @('--offline','--max-workers=2','--configure-on-demand','-I',"$PSScriptRoot/review.gradle")
    function Build-Root($dir,$sha,$root,$tasks) {
        git -C $repo archive --format=tar "--output=$work/$dir.tar" $sha -- $root shared
        python -c "import tarfile; tarfile.open('$dir.tar').extractall('$dir',filter='data')"
        & "./$dir/$root/gradlew.bat" -p "$dir/$root" @base @tasks
    }
    Build-Root cloud $server AutoVoiceServer @("-PvoiceBackend=$Backend",':app:reviewPaths')
    # Spring Boot hosts the loopback process. Its SLF4J 2 API must precede Android's transitive 1.7 API.
    $paths = @('.', (Get-Content -Raw cloud/app.cp))
    if ($Suite -in 'smoke','compat','load','ledger') {
        Build-Root device $client AutoVoice @(':common:reviewPaths',':engine:reviewPaths',':dm:reviewPaths')
        $paths += (Get-Content -Raw device/common.cp),(Get-Content -Raw device/engine.cp),(Get-Content -Raw device/dm.cp)
    }
    $cp = (($paths -split ';' | Select-Object -Unique | Where-Object { Test-Path -LiteralPath $_ }) -join ';').Replace('\','/')
    "-cp `"$cp`"" | Set-Content runtime.args
    function Copy-ServerProbe($name) {
        $source = Get-Content -Raw "$PSScriptRoot/$name"
        if (!(Test-Path cloud/AutoVoiceServer/contracts-dialogue)) {
            $source = $source -replace 'server\.contracts\.(dialogue|asr)\.', 'server.contracts.'
        }
        Set-Content $name $source -Encoding utf8
    }
    if ($Suite -in 'smoke','compat','load','ledger') {
        javac -d . -encoding UTF-8 '@runtime.args' "$PSScriptRoot/Probe.java"
        if ($Suite -eq 'ledger' -or ($Suite -eq 'load' -and 'IO-07' -in $Cases)) {
            python "$PSScriptRoot/instrument.py" $Suite
            $sources = @(Get-ChildItem *.java -Name)
            if ($Suite -eq 'ledger') {
                Copy-ServerProbe EndpointProbe.java
                $sources += 'EndpointProbe.java'
            }
            javac -d . -encoding UTF-8 '@runtime.args' @sources
        }
        $compiler = (Get-Content -Raw device/compiler.cp).Replace('\','/')
        "-cp `"$compiler`" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler -no-stdlib -no-reflect -jvm-target 21 -cp `"$cp`" -d . TurnLifecycleIT.kt Load.kt ClientAdapter.kt" | Set-Content build.args
        Copy-ServerProbe TurnLifecycleIT.kt
        Copy-Item "$PSScriptRoot/Load.kt" .
        $baseline = 'ea83ea0cfebedd1e3af518d1e9904a66980bd1cd'
        # Only adapt the temporary probe to the frozen pre-split client/server APIs.
        $probe = Get-Content -Raw TurnLifecycleIT.kt
        if ($client -eq $baseline) {
            $probe = $probe.Replace('dm.VoiceBusinessService','voicebusiness.VoiceBusinessService').
                Replace('tts.api.*','tts.*').Replace('business.api.BusinessHandler','business.BusinessHandler').
                Replace('voiceengine.api.arbiter.DecisionSink','voiceengine.arbiter.DecisionSink')
            $probe = $probe -replace '(finishStreamingTurn\(\w+\)) \{ (true|submitted\.get\(\)) \}', '$1'
        }
        if ($server -eq $baseline) {
            $probe = $probe.Replace('businesscatalog.speech.OnlineSpeechProvider','contracts.OnlineSpeechProvider')
        }
        $qwen = 'cloud/AutoVoiceServer/speech-qwen-omni/src/main/java/com/autovoice/server/speechqwenomni/QwenOmniSpeechProvider.java'
        if (!(Select-String -Quiet -SimpleMatch 'public static QwenOmniSpeechProvider create(' $qwen)) {
            $probe = $probe -replace '(?m)^val agentRuntime = .*$', ''
            $probe = $probe.Replace('QwenOmniSpeechProvider.create(', 'QwenOmniSpeechProvider(').
                Replace('com.autovoice.server.agentloop.ModelToolPolicy.NONE', 'OkHttpClient.Builder().proxy(java.net.Proxy.NO_PROXY).build()').
                Replace(', agentRuntime)', ')').Replace('agentRuntime.close()', '')
        }
        Set-Content TurnLifecycleIT.kt $probe -Encoding utf8
        $adapter = if ($client -eq $baseline -or $Suite -eq 'smoke') { 'Legacy' } else { 'Terminal' }
        Copy-Item "$PSScriptRoot/${adapter}Client.kt" ClientAdapter.kt
        java -XX:TieredStopAtLevel=1 '@build.args'
    } else {
        Copy-ServerProbe PoolIT.java
        javac -d . -encoding UTF-8 '@runtime.args' PoolIT.java
    }
    $xml = [xml]'<testsuite/>'
    $root = $xml.DocumentElement
    $root.SetAttribute('name',"$Backend-$Suite")
    $snapshots = @()
    $failed = 0
    $errors = 0
    foreach ($id in $Cases) {
        $variants = switch ($id) {
            WIRE-05 { 'enabled','serverOff','clientOff' }
            WAIT-01 {
                if ($Suite -eq 'smoke') { 'control','repair' }
                else {
                    'direct'
                    if ($client -ne $baseline) { 'dm' }
                }
            }
            BASE-01 { 'enabled','serverOff','clientOff' }
            IO-08 { 'terminal','tts','navigation','ack','tail' }
            ML-01 { 'observe' }
            IO-06 { 'control','success','failure','stream' }
            default { 'control','repair' }
        }
        if ($Suite -eq 'load') {
            $variants = 'load'
        }
        foreach ($variant in $variants) {
            $name = "$id-$variant"
            $main = if ($Suite -eq 'pool') { 'PoolIT' } else { 'review.TurnLifecycleITKt' }
            $test = $root.AppendChild($xml.CreateElement('testcase'))
            $test.SetAttribute('name',$name)
            $test.SetAttribute('classname',"$Backend.$id")
            # Bound startup and teardown too. Only this case's child is owned here.
            if ($id -eq 'IO-08') { $main = 'com.autovoice.server.gateway.EndpointProbe' }
            $arguments = @('-XX:TieredStopAtLevel=1','@runtime.args',$main,$Backend,$id,$variant,"`"$dest/$name`"")
            if ($Suite -in 'compat','ledger') {
                $arguments += @('compat',($client -ne $baseline),($server -ne $baseline))
            }
            if ($Suite -eq 'load') {
                $arguments = @('-Xms512m','-Xmx1024m','-Dt14.loopback=true') + $arguments
            }
            $child = Start-Process -FilePath "$env:JAVA_HOME/bin/java.exe" -ArgumentList $arguments `
                -WorkingDirectory $work -WindowStyle Hidden -PassThru `
                -RedirectStandardOutput "$work/$name.log" -RedirectStandardError "$work/$name.err"
            $limitMs = if ($Suite -eq 'load') { 3600000 } elseif ($id -eq 'WAIT-01') { 90000 } else { 60000 }
            if (!$child.WaitForExit($limitMs)) {
                $child.Kill()
                $child.WaitForExit()
                $result = 124
            } else {
                $child.WaitForExit()
                $result = $child.ExitCode
            }
            $child.Dispose()
            if ($Suite -in 'load','ledger') { Copy-Item "$name.log","$name.err" $dest }
            $summary = Get-Content "$name.log" | Where-Object { $_ -match '^(OBS |ASSERT |PASS$)' }
            $snapshots += @{case=$name; exit=$result; observations=@($summary -match '^OBS ')}
            Write-Host "$name exit=$result $summary"
            $test.AppendChild($xml.CreateElement('system-out')).InnerText = ($summary -join "`n")
            if ($result -eq 1 -and ($summary -match '^ASSERT ')) {
                $failed++
                $test.AppendChild($xml.CreateElement('failure')).InnerText = ($summary -join "`n")
            } elseif ($result -or 'PASS' -notin $summary) {
                $errors++
                $test.AppendChild($xml.CreateElement('error')).InnerText = "Fixture error exit=$result"
                Get-Content "$name.log","$name.err" -Tail 20
            }
        }
    }
    $root.SetAttribute('tests', [string]$root.SelectNodes('testcase').Count)
    $root.SetAttribute('failures', [string]$failed)
    $root.SetAttribute('errors', [string]$errors)
    ConvertTo-Json -InputObject $snapshots -Depth 4 | Set-Content "$dest/snapshots.json"
    $xml.Save("$dest/junit.xml")
    # Reconcile only complete wire traces. Superseded old requests on the
    # baseline intentionally have no terminal, and TTS is not a business turn.
    if (!$errors) {
        Copy-Item "$PSScriptRoot/reconcile.mjs" .
        foreach ($name in 'TURN-02-control','WAIT-07-control','IO-01-control','ML-01-observe') {
            $trace = "$dest/$name.trace.json"
            if ($name -in $snapshots.case -and $name -notin $root.SelectNodes("testcase[failure]").name) {
                node --input-type=module -e "import {reconcile} from './reconcile.mjs'; import fs from 'node:fs'; console.log(reconcile(JSON.parse(fs.readFileSync(process.argv[1]))))" $trace
            }
        }
    }
    $code = if ($errors) { 2 } elseif ($failed) { 1 } else { 0 }
} finally {
    $env:JAVA_HOME, $env:ANDROID_HOME, $env:Path = $oldJava, $oldSdk, $oldPath
    Pop-Location
    $code | Set-Content "$dest/exit.txt"
    if ((Resolve-Path -LiteralPath $work).Path -eq $work -and
        (Split-Path $work) -eq $env:TEMP -and (Split-Path $work -Leaf) -match '^av-[a-f0-9]{10}$') {
        Remove-Item -LiteralPath $work -Force -Recurse
    }
}
if (!$code -and $Suite -in 'ledger','compat','load') {
    try { node "$PSScriptRoot/gate.mjs" subset $dest }
    catch {
        2 | Set-Content "$dest/exit.txt"
        throw
    }
}
exit $code
