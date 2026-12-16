# Run only on a dedicated test device. Android instrumentation stops its target process.
[CmdletBinding()]
param([Parameter(Mandatory)][string] $Serial)

$ErrorActionPreference = 'Stop'
function Invoke-DeviceRead([string[]] $Arguments) {
    $lines = & adb -s $Serial shell @Arguments
    if ($LASTEXITCODE -ne 0 -or !$lines) { throw 'Cannot verify device state' }
    return $lines -join "`n"
}

$instrumentation = Invoke-DeviceRead @('pm','list','instrumentation')
if ($instrumentation -notmatch 'com\.autovoice\.app\.navprobe/[^ ]+ \(target=com\.autovoice\.app\)') {
    throw 'Install the iFlytek devNavigationProbe test APK first.'
}
$assistant = Invoke-DeviceRead @('settings','get','secure','voice_interaction_service')
$services = Invoke-DeviceRead @('dumpsys','activity','services','com.autovoice.app')
if ($assistant.Trim() -notmatch '^(null|[\w.]+/[\w.$]+)$' -or
    $assistant.Trim() -match '^com\.autovoice\.app/' -or
    $services -notmatch 'ACTIVITY MANAGER SERVICES' -or
    $services -match 'isForeground=true|startRequested=true') {
    throw 'Skipped. Instrumentation interrupts the default assistant or active background services. Use a dedicated test phone.'
}
$result = & adb -s $Serial shell am instrument -w -e devNavigation true -e class com.autovoice.app.NavigationTimingTest com.autovoice.app.navprobe/androidx.test.runner.AndroidJUnitRunner
$result
if ($LASTEXITCODE -ne 0 -or ($result -join "`n") -notmatch 'OK \(1 test\)') { throw 'Navigation probe failed' }
