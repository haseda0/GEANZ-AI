param(
    [string]$Action = "inspect",
    [string]$Query = ""
)

$ErrorActionPreference = "SilentlyContinue"
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8

Add-Type -AssemblyName UIAutomationClient, UIAutomationTypes
Add-Type @"
using System;
using System.Runtime.InteropServices;
public class WinUiaNative {
    [DllImport("user32.dll")]
    public static extern IntPtr GetForegroundWindow();
}
"@

$hwnd = [WinUiaNative]::GetForegroundWindow()
if ($hwnd -eq [IntPtr]::Zero) {
    Write-Output "[]"
    exit 0
}

$win = [System.Windows.Automation.AutomationElement]::FromHandle($hwnd)
if (-not $win) {
    Write-Output "[]"
    exit 0
}

$types = @(
    [System.Windows.Automation.ControlType]::Button,
    [System.Windows.Automation.ControlType]::Edit,
    [System.Windows.Automation.ControlType]::Document,
    [System.Windows.Automation.ControlType]::MenuItem,
    [System.Windows.Automation.ControlType]::TabItem,
    [System.Windows.Automation.ControlType]::Hyperlink,
    [System.Windows.Automation.ControlType]::ListItem,
    [System.Windows.Automation.ControlType]::CheckBox,
    [System.Windows.Automation.ControlType]::ComboBox,
    [System.Windows.Automation.ControlType]::RadioButton
)

[System.Windows.Automation.Condition[]]$conds = @($types | ForEach-Object {
    New-Object System.Windows.Automation.PropertyCondition([System.Windows.Automation.AutomationElement]::ControlTypeProperty, $_)
})
$orCond = New-Object System.Windows.Automation.OrCondition($conds)
$found = $win.FindAll([System.Windows.Automation.TreeScope]::Descendants, $orCond)

$items = New-Object System.Collections.ArrayList
foreach ($el in $found) {
    if ($items.Count -ge 100) { break }
    try {
        $name = ($el.Current.Name | Out-String).Trim()
        if (-not $name) { continue }
        $rect = $el.Current.BoundingRectangle
        if ($el.Current.IsOffscreen -or $rect.Width -lt 8 -or $rect.Height -lt 8) { continue }
        $ct = ($el.Current.ControlType.ProgrammaticName -replace "^ControlType\.", "")
        [void]$items.Add([PSCustomObject]@{
            name = $name
            type = $ct
            x = [int]($rect.Left + ($rect.Width / 2))
            y = [int]($rect.Top + ($rect.Height / 2))
            el = $el
        })
    } catch {}
}

if ($Action -eq "inspect") {
    $out = @($items | ForEach-Object {
        [PSCustomObject]@{ name = $_.name; type = $_.type; x = $_.x; y = $_.y }
    })
    if ($out.Count -eq 0) {
        Write-Output "[]"
    } else {
        ConvertTo-Json -InputObject $out -Compress
    }
    exit 0
}

if ($Action -eq "find") {
    $q = ($Query | Out-String).Trim().ToLower()
    $match = $items | Where-Object { $_.name.ToLower() -eq $q } | Select-Object -First 1
    if (-not $match) {
        $match = $items | Where-Object { $_.name.ToLower().Contains($q) } | Select-Object -First 1
    }
    if ($match) {
        $invokeOk = $false
        try {
            $pat = $match.el.GetCurrentPattern([System.Windows.Automation.InvokePattern]::Pattern)
            if ($pat) {
                $pat.Invoke()
                $invokeOk = $true
            }
        } catch {}
        [PSCustomObject]@{
            found = $true
            invoked = $invokeOk
            name = $match.name
            type = $match.type
            x = $match.x
            y = $match.y
        } | ConvertTo-Json -Compress
    } else {
        [PSCustomObject]@{ found = $false } | ConvertTo-Json -Compress
    }
    exit 0
}
