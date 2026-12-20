#Requires -Version 7.4
param([Parameter(Mandatory)][string]$Out, [ValidateSet('events','classic','hybrid')][string]$Mode='events')
$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $true
$dest = [IO.Path]::GetFullPath($Out, $PWD.Path)
New-Item -Type Directory $dest | Out-Null
git rev-parse HEAD > "$dest/sha.txt"
$env:Path = "$env:JAVA_HOME/bin;$env:Path"
$server = 'AutoVoiceServer'
$init = Get-Content -Raw "$PSScriptRoot/../review.gradle"
$init.Replace('p.rootDir.parentFile', "new File(System.getProperty('meter.dir'))") | Set-Content "$dest/meter.gradle"
& "$server/gradlew.bat" -p $server --offline --max-workers=2 --configure-on-demand -I "$dest/meter.gradle" "-Dmeter.dir=$dest" -PvoiceBackend=omni :app:reviewPaths
$cp = (Get-Content -Raw "$dest/app.cp").Replace('\','/')
$env:ANDROID_HOME ??= "$env:LOCALAPPDATA/Android/Sdk"
& ./AutoVoice/gradlew.bat -p AutoVoice --offline --max-workers=2 --configure-on-demand -I "$dest/meter.gradle" "-Dmeter.dir=$dest" :engine:reviewPaths
$cp += ';' + (Get-Content -Raw "$dest/engine.cp").Replace('\','/')
$cp = (($cp -split ';' | Select-Object -Unique | Where-Object { Test-Path -LiteralPath $_ }) -join ';')
$compiler = (Get-Content -Raw "$dest/compiler.cp").Replace('\','/')
"-cp `"$compiler`" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler -no-stdlib -no-reflect -jvm-target 21 -cp `"$cp`" -d `"$($dest.Replace('\','/'))`"" | Set-Content "$dest/build.args"
java -XX:TieredStopAtLevel=1 "@$dest/build.args" "$PSScriptRoot/DeviceWin.kt"
"-cp `"$($dest.Replace('\','/'));$cp`"" | Set-Content "$dest/runtime.args"
# Observe the real executor after task.run returns. Never write production sources.
$src = Get-Content -Raw "$server/llm/src/main/java/com/autovoice/server/llm/DeepSeekLlmProvider.java"
# AgentLoop executes HTTP on a separate budget executor.
$src = $src.Replace('JsonNode message = callChat(', 'MeterIT.HTTP_ID.set(utteranceId); JsonNode message = callChat(').Replace('phase(utteranceId, "model",', 'MeterIT.HTTP_ID.remove(); phase(utteranceId, "model",')
$anchor = '}, new ThreadPoolExecutor.AbortPolicy());'
if ($src.Split($anchor).Length -ne 2) { throw 'executor changed' }
$src.Replace($anchor, @"
}, new ThreadPoolExecutor.AbortPolicy()) {
            @Override protected void afterExecute(Runnable r, Throwable error) {
                MeterIT.releaseWorker();
            }
        };
"@
) | Set-Content "$dest/DeepSeekLlmProvider.java"
javac -encoding UTF-8 -d $dest "@$dest/runtime.args" "$dest/DeepSeekLlmProvider.java" "$PSScriptRoot/MeterIT.java" "$PSScriptRoot/Admission.java"
[string[]]$record = if ($Mode -ne 'events') { @("-XX:StartFlightRecording=settings=profile,filename=$dest/meter.jfr") } else { @() }
java -Xmx1024m @record "@$dest/runtime.args" com.autovoice.server.llm.MeterIT $dest $Mode
