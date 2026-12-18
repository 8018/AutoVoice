# Run after building the three bootJars and running candidate.py --prepare in WSL.
$ErrorActionPreference = "Stop"
$root = Resolve-Path "$PSScriptRoot\..\..\.."
Push-Location $root
try {
    $out = "SDK/safety6"
    $module = "AutoVoiceServer/content-safety"
    $cp = "$module/build/classes/java/main;$module/build/resources/main"
    $files = @{
        "SDK/safety4-independent.tsv" = "previous.txt"
        "$module/src/test/resources/safety/holdout.tsv" = "holdout-previous.txt"
        "$out/extra.tsv" = "extra.txt"
        "$PSScriptRoot/zh-context.tsv" = "zh.txt"
    }
    foreach ($source in $files.Keys) {
        & "$env:JAVA_HOME/bin/java.exe" -cp $cp "$PSScriptRoot/GateReplay.java" $source "$out/$($files[$source])"
        if ($LASTEXITCODE) { throw "Gate replay failed for $source" }
    }
    $lib = New-Item -ItemType Directory -Force "$out/compile-$([guid]::NewGuid())"
    $jar = [IO.Compression.ZipFile]::OpenRead((Resolve-Path "AutoVoiceServer/app/build/libs/app.jar"))
    try {
        foreach ($entry in $jar.Entries) {
            if ($entry.FullName -like "BOOT-INF/lib/*.jar") {
                [IO.Compression.ZipFileExtensions]::ExtractToFile($entry, (Join-Path $lib.FullName $entry.Name))
            }
        }
    } finally { $jar.Dispose() }
    & "$env:JAVA_HOME/bin/javac.exe" -encoding UTF-8 -cp "$($lib.FullName)/*" -d "$out/classes" "$PSScriptRoot/HarnessInit.java"
    if ($LASTEXITCODE) { throw "Harness compilation failed" }
} finally { Pop-Location }
