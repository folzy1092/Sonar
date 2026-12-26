param(
    [Parameter(Mandatory)][int]$SonarId,
    [Parameter(Mandatory)][string]$OutputDirectory
)

$ErrorActionPreference = 'Stop'
if ($env:RUNNER_ENVIRONMENT -ne 'github-hosted') { throw 'Requires a fresh hosted Windows runner' }
$sonar = Get-Process -Id $SonarId
$handle = $sonar.MainWindowHandle
if ($sonar.ProcessName -ne 'sonar' -or $handle -eq [IntPtr]::Zero) { throw 'No installed Sonar window' }

# Снимаем только окно установленного приложения, без рабочего стола.
Add-Type -AssemblyName System.Drawing
Add-Type -TypeDefinition @'
using System;
using System.Runtime.InteropServices;
public static class SonarPreviewWindow {
    [StructLayout(LayoutKind.Sequential)]
    public struct Rect { public int Left, Top, Right, Bottom; }
    [DllImport("user32.dll")] public static extern bool GetWindowRect(IntPtr window, out Rect rect);
    [DllImport("user32.dll")] public static extern bool PrintWindow(IntPtr window, IntPtr dc, uint flags);
}
'@
$rect = New-Object 'SonarPreviewWindow+Rect'
if (-not [SonarPreviewWindow]::GetWindowRect($handle, [ref]$rect)) { throw 'Missing window bounds' }
$width = $rect.Right - $rect.Left
$height = $rect.Bottom - $rect.Top
if ($width -le 0 -or $height -le 0 -or $width -gt 8192 -or $height -gt 8192) { throw 'Invalid window bounds' }
$result = [ordered]@{ width = $width; height = $height; captured = $false }
$image = [System.Drawing.Bitmap]::new($width, $height, [System.Drawing.Imaging.PixelFormat]::Format24bppRgb)
try {
    $graphics = [System.Drawing.Graphics]::FromImage($image)
    try {
        $dc = $graphics.GetHdc()
        try { $result.captured = [SonarPreviewWindow]::PrintWindow($handle, $dc, 2) }
        finally { $graphics.ReleaseHdc($dc) }
    } finally { $graphics.Dispose() }
    if ($result.captured) {
        $image.Save((Join-Path $OutputDirectory 'native-window.png'), [System.Drawing.Imaging.ImageFormat]::Png)
    }
} finally { $image.Dispose() }

# Отдельно проверяем доступность элементов. Никаких действий и чтения текста.
try {
    Add-Type -AssemblyName UIAutomationClient, UIAutomationTypes
    $window = [System.Windows.Automation.AutomationElement]::FromHandle($handle)
    $scope = [System.Windows.Automation.TreeScope]::Descendants
    $property = [System.Windows.Automation.AutomationElement]::ControlTypeProperty
    foreach ($kind in @('Button','Document')) {
        $type = [System.Windows.Automation.ControlType]::$kind
        $filter = [System.Windows.Automation.PropertyCondition]::new($property, $type)
        $result[$kind.ToLowerInvariant() + 's'] = $window.FindAll($scope, $filter).Count
    }
} catch { $result['automation'] = 'unavailable' }
$result | ConvertTo-Json -Compress
