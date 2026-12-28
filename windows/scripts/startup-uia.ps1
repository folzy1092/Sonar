# T08. A single instance on a disposable Windows runner.
$ErrorActionPreference = 'Stop'
Add-Type -AssemblyName UIAutomationClient,UIAutomationTypes
$auto = [System.Windows.Automation.AutomationElement]
$scope = [System.Windows.Automation.TreeScope]::Descendants
$invoke = [System.Windows.Automation.InvokePattern]::Pattern

function Wait-SonarControl($process, $name, $kind) {
    $end = [DateTime]::UtcNow.AddSeconds(25)
    $condition = [System.Windows.Automation.PropertyCondition]::new($auto::NameProperty, $name)
    do {
        $process.Refresh()
        if ($process.HasExited) { throw 'NSIS process exited' }
        if ($process.MainWindowHandle -ne 0) {
            try {
                $window = $auto::FromHandle($process.MainWindowHandle)
                foreach ($node in $window.FindAll($scope, $condition)) {
                    $info = $node.Current
                    if ($info.ControlType -eq $kind -and $info.IsEnabled -and !$info.IsOffscreen) {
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
        if ($appWindow -ne 0) {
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
    if (!$app.CloseMainWindow()) { throw 'Close request failed' }
    $end = [DateTime]::UtcNow.AddSeconds(10)
    do {
        Start-Sleep -Milliseconds 50
        $app.Refresh()
        if ($app.HasExited) { throw 'Expected a running tray process' }
    } while ($app.MainWindowHandle -ne 0 -and [DateTime]::UtcNow -lt $end)
    if ($app.MainWindowHandle -ne 0) { throw 'Window is still visible' }
    $clock.Restart()
    $wake = Start-Process -FilePath $exe -PassThru
    try {
        $null = Wait-SonarControl $app 'Playlists' $tab
        $returnTime = $clock.ElapsedMilliseconds
        if (!$wake.WaitForExit(10000) -or $wake.ExitCode -ne 0) { throw 'Second launch did not hand off' }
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
