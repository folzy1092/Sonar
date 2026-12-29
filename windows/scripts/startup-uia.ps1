# T08 starts its own process. Preview checks the instance already launched after NSIS.
param([int]$PreviewPid = 0)
$ErrorActionPreference = 'Stop'
Add-Type -AssemblyName UIAutomationClient,UIAutomationTypes
$auto = [System.Windows.Automation.AutomationElement]
$scope = [System.Windows.Automation.TreeScope]::Descendants
$invoke = [System.Windows.Automation.InvokePattern]::Pattern

# MainWindowHandle can select a different top-level window after a hide.
# Track the HWND that contained the Library tab throughout the round trip.
Add-Type -TypeDefinition @'
using System;
using System.Runtime.InteropServices;
public static class SonarWindowState {
    [DllImport("user32.dll")] public static extern bool IsWindowVisible(IntPtr hwnd);
    [DllImport("user32.dll")] public static extern uint GetWindowThreadProcessId(IntPtr hwnd, out uint pid);
}
'@

function Test-SonarWindowVisible($process, [IntPtr]$handle) {
    [uint32]$ownerId = 0
    $threadId = [SonarWindowState]::GetWindowThreadProcessId($handle, [ref]$ownerId)
    if (!$threadId -or $ownerId -ne $process.Id) { throw 'Lost the initial window' }
    return [SonarWindowState]::IsWindowVisible($handle)
}

function Wait-SonarControl($process, $name, $kind, $enabled = $true) {
    $end = [DateTime]::UtcNow.AddSeconds(25)
    $condition = [System.Windows.Automation.PropertyCondition]::new($auto::NameProperty, $name)
    do {
        $process.Refresh()
        if ($process.HasExited) { throw 'NSIS process exited' }
        if ($process.MainWindowHandle -ne [IntPtr]::Zero) {
            try {
                $window = $auto::FromHandle($process.MainWindowHandle)
                foreach ($node in $window.FindAll($scope, $condition)) {
                    $info = $node.Current
                    if ($info.ControlType -eq $kind -and $info.IsEnabled -eq $enabled -and !$info.IsOffscreen) {
                        return $node
                    }
                }
            } catch [System.Windows.Automation.ElementNotAvailableException] {
                # The splash window has been replaced.
            }
        }
        Start-Sleep -Milliseconds 40
    } while ([DateTime]::UtcNow -lt $end)
    if ($env:GITHUB_REF -eq 'refs/heads/task/macos-local' -and $env:RUNNER_ENVIRONMENT -eq 'github-hosted') {
        $appWindow = $process.MainWindowHandle
        $buttons = 0
        $matchesFound = 0
        if ($appWindow -ne [IntPtr]::Zero) {
            $root = $auto::FromHandle($appWindow)
            $buttonCondition = [System.Windows.Automation.PropertyCondition]::new($auto::ControlTypeProperty, $button)
            $controls = $root.FindAll($scope, $buttonCondition)
            $buttons = $controls.Count
            $blank = @($controls | Where-Object { !$_.Current.Name }).Count
            $width = [int]$root.Current.BoundingRectangle.Width
            Write-Host "UIA width=$width unnamed=$blank"
            foreach ($control in $controls) {
                $label = $control.Current.Name
                if ($label -match '^[a-zA-Z ]{1,25}$') { Write-Host "UIA control=$label" }
            }
            $matchesFound = $root.FindAll($scope, $condition).Count
        }
        Write-Host "UIA window=$appWindow buttons=$buttons matches=$matchesFound"
    }
    throw "UIA timeout for $name"
}

$exe = $env:SONAR_CHECK_EXE
$button = [System.Windows.Automation.ControlType]::Button
$tab = [System.Windows.Automation.ControlType]::TabItem
if ($PreviewPid) {
    if ($env:GITHUB_JOB -ne 'preview' -or $env:GITHUB_ACTIONS -ne 'true' -or
        $env:RUNNER_ENVIRONMENT -ne 'github-hosted' -or $env:RUNNER_OS -ne 'Windows' -or
        $env:GITHUB_REF -eq 'refs/heads/dev') { throw 'Requires a hosted Windows preview job' }
    $app = Get-Process -Id $PreviewPid
    if ($app.ProcessName -ne 'sonar' -or $app.Path -ne $exe) { throw 'Unexpected preview process' }
    $offline = Wait-SonarControl $app 'Listen offline without signing in' $button
    $initialWindow = $app.MainWindowHandle
    if (!(Test-SonarWindowVisible $app $initialWindow)) { throw 'No visible preview window' }
    $offline.GetCurrentPattern($invoke).Invoke()
    'offline'
    $library = Wait-SonarControl $app 'Library' $button
    $library.GetCurrentPattern($invoke).Invoke()
    'library'
    $null = Wait-SonarControl $app 'Playlists' $tab
    'playlists'
    $null = Wait-SonarControl $app "Offline: only what's on this computer" ([System.Windows.Automation.ControlType]::Text)
    'offline-confirmed'
    $player = Wait-SonarControl $app 'Player' $button
    $player.GetCurrentPattern($invoke).Invoke()
    'player'
    # The Player page has a disabled track menu until a track is selected.
    $null = Wait-SonarControl $app 'Track menu' $button $false
    if ($app.MainWindowHandle -ne $initialWindow -or !(Test-SonarWindowVisible $app $initialWindow)) {
        throw 'Lost the initial preview window'
    }
    'empty-player'
    return
}

$clock = [System.Diagnostics.Stopwatch]::StartNew()
$app = Start-Process -FilePath $exe -PassThru
try {
    $library = Wait-SonarControl $app 'Library' $button
    $first = $clock.ElapsedMilliseconds
    if ($env:GITHUB_REF -eq 'refs/heads/task/macos-local') {
        $root = $auto::FromHandle($app.MainWindowHandle)
        $width = [int]$root.Current.BoundingRectangle.Width
        Write-Host "UIA Library found, width=$width"
    }
    $library.GetCurrentPattern($invoke).Invoke()
    $null = Wait-SonarControl $app 'Playlists' $tab
    $ready = $clock.ElapsedMilliseconds
    $initialWindow = $app.MainWindowHandle
    if (!(Test-SonarWindowVisible $app $initialWindow)) { throw 'Main window was hidden at startup' }
    if (!$app.CloseMainWindow()) { throw 'Close request failed' }
    $end = [DateTime]::UtcNow.AddSeconds(10)
    do {
        Start-Sleep -Milliseconds 50
        $app.Refresh()
        if ($app.HasExited) { throw 'Expected a running tray process' }
        $visible = Test-SonarWindowVisible $app $initialWindow
    } while ($visible -and [DateTime]::UtcNow -lt $end)
    if ($env:GITHUB_REF -eq 'refs/heads/task/macos-local') {
        Write-Host "UIA tray visible=$visible main=$($app.MainWindowHandle) initial=$initialWindow"
    }
    if ($visible) { throw 'Initial window is still visible' }
    $clock.Restart()
    $wake = Start-Process -FilePath $exe -PassThru
    try {
        $null = Wait-SonarControl $app 'Playlists' $tab
        $returnTime = $clock.ElapsedMilliseconds
        if (!$wake.WaitForExit(10000) -or $wake.ExitCode -ne 0) { throw 'Second launch did not hand off' }
        $app.Refresh()
        if ($app.MainWindowHandle -ne $initialWindow -or !(Test-SonarWindowVisible $app $initialWindow)) {
            throw 'Second launch did not restore the initial window'
        }
        $player = Wait-SonarControl $app 'Player' $button
        $player.GetCurrentPattern($invoke).Invoke()
        if ($app.HasExited -or $app.Path -ne $exe) { throw 'Lost initial process' }
        @{launch_to_button_ms=$first; launch_to_library_tab_ms=$ready; tray_to_library_tab_ms=$returnTime} | ConvertTo-Json -Compress
    } finally {
        if (!$wake.HasExited) { $wake.Kill(); $wake.WaitForExit() }
    }
} finally {
    if (!$app.HasExited) { $app.Kill(); $app.WaitForExit() }
}
