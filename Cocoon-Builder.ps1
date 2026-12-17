<#
  Cocoon for Windows - builder window. Started by Build-Cocoon.bat.
  Builds Cocoon from the user's own Cocoon .apk (gradlew translate :host:launcher) and starts it.
  Command-line build without this window: Build-Cocoon.ps1 -Apk C:\path\cocoon.apk
  (ASCII only: Windows PowerShell 5.1 reads scripts without a BOM as ANSI.)
#>
param([string]$Apk)   # optional: an APK to start with (Build-Cocoon.bat passes a file dropped on it)
$ErrorActionPreference = 'Continue'
Set-Location -LiteralPath $PSScriptRoot
Add-Type -AssemblyName System.Windows.Forms, System.Drawing
[Windows.Forms.Application]::EnableVisualStyles()

# --- Cocoon's colours (dark theme, default accent) ----------------------------------------
function Rgb([string]$h) { [Drawing.ColorTranslator]::FromHtml($h) }
$C = @{
    Bg = Rgb '#262626'; Card = Rgb '#333333'; Field = Rgb '#474747'; FieldHover = Rgb '#555555'
    Text = Rgb '#FFFFFF'; Dim = Rgb '#B8B8B8'; Accent = Rgb '#3DD7A1'; AccentHover = Rgb '#5FE0B3'
    AccentOff = Rgb '#2E5E4E'; Bad = Rgb '#F06A6A'
}
# Cocoon's font (Nunito) and grub from 'assets for builder'; Segoe UI if the font is missing.
$Assets = Join-Path $PSScriptRoot 'assets for builder'
$Font = 'Segoe UI'; $Nunito = $false
$fontFile = Join-Path $Assets 'font.ttf'
if (Test-Path -LiteralPath $fontFile) {
    try {
        # GDI (labels, buttons) and GDI+ (Font objects) each need to know the font; private to this process.
        Add-Type -Namespace Cocoon -Name Gdi -MemberDefinition '[DllImport("gdi32.dll", CharSet = CharSet.Unicode)] public static extern int AddFontResourceEx(string file, uint flags, IntPtr reserved);'
        [void][Cocoon.Gdi]::AddFontResourceEx($fontFile, 0x10, [IntPtr]::Zero)
        $Fonts = New-Object Drawing.Text.PrivateFontCollection; $Fonts.AddFontFile($fontFile)
        $Font = $Fonts.Families[0]; $Nunito = $true
    } catch { }
}
# The font file is already extra bold: never thicken it further.
function Style($style) { if ($Nunito) { [Drawing.FontStyle]::Regular } else { [Drawing.FontStyle]$style } }
$Check = [string][char]0x2713; $Cross = [string][char]0x2717; $Dot = [string][char]0x2022

# --- Small helpers --------------------------------------------------------------------------
function Round($ctl, [int]$r) {
    $p = New-Object Drawing.Drawing2D.GraphicsPath
    $w = $ctl.Width; $h = $ctl.Height; $d = 2 * $r
    $p.AddArc(0, 0, $d, $d, 180, 90); $p.AddArc($w - $d, 0, $d, $d, 270, 90)
    $p.AddArc($w - $d, $h - $d, $d, $d, 0, 90); $p.AddArc(0, $h - $d, $d, $d, 90, 90); $p.CloseFigure()
    $ctl.Region = New-Object Drawing.Region($p)
}
function Label($text, [int]$x, [int]$y, [int]$w, [int]$h, [float]$size = 10, $style = 'Regular', $color = $C.Text) {
    $l = New-Object Windows.Forms.Label
    $l.Text = $text; $l.SetBounds($x, $y, $w, $h); $l.ForeColor = $color; $l.BackColor = [Drawing.Color]::Transparent
    $l.Font = New-Object Drawing.Font($Font, $size, (Style $style)); $l
}
function Button($text, [int]$x, [int]$y, [int]$w, [int]$h, [bool]$accent) {
    $b = New-Object Windows.Forms.Button
    $b.Text = $text; $b.SetBounds($x, $y, $w, $h); $b.FlatStyle = 'Flat'; $b.FlatAppearance.BorderSize = 0
    $b.Cursor = [Windows.Forms.Cursors]::Hand; $b.Font = New-Object Drawing.Font($Font, [float]$(if ($accent) { 12 } else { 10 }), (Style 'Bold'))
    $b | Add-Member NoteProperty Accent $accent
    $b.FlatAppearance.MouseOverBackColor = $(if ($accent) { $C.AccentHover } else { $C.FieldHover })
    $b.FlatAppearance.MouseDownBackColor = $b.FlatAppearance.MouseOverBackColor
    Paint-Button $b; Round $b 10; $b
}
function Paint-Button($b) {
    if ($b.Accent) { $b.BackColor = $(if ($b.Enabled) { $C.Accent } else { $C.AccentOff }); $b.ForeColor = $(if ($b.Enabled) { $C.Text } else { $C.Dim }) }
    else { $b.BackColor = $C.Field; $b.ForeColor = $(if ($b.Enabled) { $C.Text } else { $C.Dim }) }
}
function Card([int]$y, [int]$h) {
    $p = New-Object Windows.Forms.Panel
    $p.SetBounds(24, $y, 552, $h); $p.BackColor = $C.Card; Round $p 14; $form.Controls.Add($p); $p
}
function Link($text, $url) {
    $l = New-Object Windows.Forms.LinkLabel
    $l.Text = $text; $l.AutoSize = $true; $l.LinkColor = $C.Accent; $l.ActiveLinkColor = $C.AccentHover; $l.LinkBehavior = 'HoverUnderline'
    $l.BackColor = [Drawing.Color]::Transparent; $l.Font = New-Object Drawing.Font($Font, 10)
    if ($url) { $l.Add_LinkClicked({ Start-Process $url }.GetNewClosure()) }; $l
}

# --- Checks ---------------------------------------------------------------------------------
function Test-Java {
    foreach ($j in @("$env:JAVA_HOME\bin\java.exe", (Get-Command java -ErrorAction SilentlyContinue).Source)) {
        if ($j -and (Test-Path -LiteralPath $j)) {
            $v = (& $j -version 2>&1 | Out-String)
            if ($v -match 'version "(\d+)' -and [int]$Matches[1] -ge 21) { return $true }
        }
    }
    $false
}
function Test-Built { (Test-Path -LiteralPath (Join-Path $PSScriptRoot 'Cocoon.bat')) -and (Test-Path -LiteralPath (Join-Path $PSScriptRoot 'build\launch.args')) }

# --- Window ---------------------------------------------------------------------------------
$SmallH = 508; $BigH = 724   # window height without / with the details box
$form = New-Object Windows.Forms.Form
$form.Text = 'Cocoon for Windows'; $form.ClientSize = New-Object Drawing.Size(600, $SmallH)
$form.BackColor = $C.Bg; $form.ForeColor = $C.Text; $form.FormBorderStyle = 'FixedSingle'; $form.MaximizeBox = $false
$form.StartPosition = 'CenterScreen'; $form.Font = New-Object Drawing.Font($Font, 10)

$form.Controls.Add((Label 'Cocoon for Windows' 24 18 552 40 20 'Bold'))
$form.Controls.Add((Label 'Builds Cocoon from your own Cocoon app file (.apk). Everything stays on this PC.' 26 58 552 22 10 'Regular' $C.Dim))

# 1. What you need
$need = Card 92 92
$need.Controls.Add((Label '1   What you need' 18 12 300 24 11 'Bold'))
$javaLbl = Label '' 18 44 150 24 10.5
$javaGet = Link 'Get Java 21' 'https://adoptium.net/temurin/releases/?version=21'; $javaGet.Location = New-Object Drawing.Point(170, 46)
$recheck = Link 'Check again' ''; $recheck.Location = New-Object Drawing.Point(460, 14); $recheck.Font = New-Object Drawing.Font($Font, 9)
$need.Controls.AddRange(@($javaLbl, $javaGet, $recheck))

# 2. Your Cocoon app
$app = Card 196 92
$app.Controls.Add((Label '2   Your Cocoon app' 18 12 300 24 11 'Bold'))
$apkLbl = Label 'No file chosen yet' 18 46 380 24 10 'Regular' $C.Dim
$apkLbl.AutoEllipsis = $true
$choose = Button 'Choose APK...' 404 38 130 36 $false
$app.Controls.AddRange(@($apkLbl, $choose))

# 3. Build
$build = Button 'Build Cocoon' 24 338 552 50 $true
$form.Controls.Add($build)
# A small grub sitting on the Build button (pixel art: drawn at 1/3 size, 2 screen pixels per art pixel).
$grubFile = Join-Path $Assets 'grub.png'
if (Test-Path -LiteralPath $grubFile) {
    $src = [Drawing.Image]::FromFile($grubFile)
    $gw = [int][Math]::Round($src.Width / 3); $gh = [int][Math]::Round($src.Height / 3)
    $img = New-Object Drawing.Bitmap $gw, $gh
    $g = [Drawing.Graphics]::FromImage($img); $g.InterpolationMode = 'NearestNeighbor'; $g.PixelOffsetMode = 'Half'
    $g.DrawImage($src, 0, 0, $gw, $gh); $g.Dispose(); $src.Dispose()
    $grub = New-Object Windows.Forms.PictureBox
    $grub.Image = $img; $grub.SizeMode = 'AutoSize'; $grub.BackColor = $C.Bg
    $grub.Location = New-Object Drawing.Point((300 - [int]($gw / 2)), ($build.Top - $gh))
    $form.Controls.Add($grub)
}
$barBack = New-Object Windows.Forms.Panel; $barBack.SetBounds(24, 400, 552, 8); $barBack.BackColor = $C.Field; Round $barBack 4
$barFill = New-Object Windows.Forms.Panel; $barFill.SetBounds(0, 0, 0, 8); $barFill.BackColor = $C.Accent
$barBack.Controls.Add($barFill); $form.Controls.Add($barBack)
$status = Label '' 24 414 552 24 10 'Regular' $C.Dim
$form.Controls.Add($status)

# Bottom row
$details = Link 'Show details' ''; $details.Location = New-Object Drawing.Point(24, 462)
$openDir = Button 'Open folder' 300 452 120 38 $false
$start = Button 'Start Cocoon' 432 452 144 38 $true
$form.Controls.AddRange(@($details, $openDir, $start))

$log = New-Object Windows.Forms.TextBox
$log.Multiline = $true; $log.ReadOnly = $true; $log.ScrollBars = 'Vertical'; $log.WordWrap = $false
$log.SetBounds(24, 506, 552, 200); $log.BackColor = $C.Card; $log.ForeColor = $C.Dim; $log.BorderStyle = 'None'
$log.Font = New-Object Drawing.Font('Consolas', 8.5); $log.Visible = $false
$form.Controls.Add($log)

# --- State ----------------------------------------------------------------------------------
$state = @{ Java = $false; Apk = $null; Proc = $null; LogPath = $null; LogPos = 0; Weight = 0; Building = $false; Tail = '' }
$weights = [ordered]@{ 'baksmali_' = 3; 'smali_' = 5; 'dex2jar_' = 5; 'fixCtorShortcuts' = 1; 'decodeManifest' = 4; 'fixFrames' = 14; 'packageInputs' = 4; 'host:compileJava' = 3 }
function Weight($task) { foreach ($k in $weights.Keys) { if ($task -like "*$k*") { return $weights[$k] } }; 1 }
# The tasks of a full build (gradlew translate :host:launcher), for the progress bar.
$allTasks = @('cocoonTools', 'extractApk', 'decodeManifest') + (1..6 | ForEach-Object { 'baksmali_' }) + @('fixCtorShortcuts') +
    (1..6 | ForEach-Object { 'smali_'; 'dex2jar_' }) + @('translateDex', 'packageInputs') + (1..6 | ForEach-Object { 'translator:' }) +
    @('fixFrames', 'translate', 'host:compileJava', 'host:processResources', 'host:classes', 'host:unpackAars', 'host:launcher')
$totalWeight = 0; foreach ($t in $allTasks) { $totalWeight += (Weight $t) }
$friendly = [ordered]@{
    'cocoonTools' = 'Preparing the build tools'; 'extractApk' = 'Unpacking your APK'; 'decodeManifest' = 'Reading the app manifest'; 'baksmali_' = 'Taking the app code apart'
    'fixCtorShortcuts' = 'Repairing app code for Windows'; 'smali_' = 'Putting the app code back together'; 'dex2jar_' = 'Converting the app code to Java'
    'packageInputs' = 'Packing the app'; 'translator:' = 'Preparing the translator'; 'fixFrames' = 'Checking every class (the longest step)'
    'host:' = 'Building the Windows side'; 'launcher' = 'Finishing up'
}
function Friendly($task) { foreach ($k in $friendly.Keys) { if ($task -like "*$k*") { return $friendly[$k] } }; $null }

function Set-Progress([double]$f) { $barFill.Width = [int]([Math]::Max(0.0, [Math]::Min(1.0, $f)) * $barBack.Width) }
function Set-Status($text, $color = $C.Dim) { $status.Text = $text; $status.ForeColor = $color }
function Refresh-Ui {
    $javaLbl.Text = $(if ($state.Java) { "$Check  Java 21" } else { "$Cross  Java 21 missing" }); $javaLbl.ForeColor = $(if ($state.Java) { $C.Accent } else { $C.Bad })
    $javaGet.Visible = -not $state.Java
    $build.Enabled = $state.Java -and $state.Apk -and -not $state.Building
    $choose.Enabled = -not $state.Building
    $start.Enabled = (Test-Built) -and -not $state.Building
    foreach ($b in @($build, $choose, $start)) { Paint-Button $b }
}
function Check-Needs {
    Set-Status 'Checking this PC...'; $form.Refresh()
    $state.Java = Test-Java
    if ($state.Java) {
        if (Test-Built) { Set-Status 'Cocoon is built. Start it, or build again from another APK.' $C.Accent; Set-Progress 1 }
        else { Set-Status 'Ready. Choose your Cocoon APK, then Build.' }
    } else { Set-Status 'Install what is missing, then click "Check again".' $C.Bad }
    Refresh-Ui
}

# --- Actions --------------------------------------------------------------------------------
$recheck.Add_LinkClicked({ Check-Needs })
$details.Add_LinkClicked({
    $show = -not $log.Visible; $log.Visible = $show
    $form.ClientSize = New-Object Drawing.Size(600, $(if ($show) { $BigH } else { $SmallH }))
    $details.Text = $(if ($show) { 'Hide details' } else { 'Show details' })
    if ($show) { $log.SelectionStart = $log.TextLength; $log.ScrollToCaret() }
})
function Select-Apk([string]$f) {
    $ok = $false
    try { $s = [IO.File]::OpenRead($f); $sig = New-Object byte[] 2; [void]$s.Read($sig, 0, 2); $s.Close(); $ok = $sig[0] -eq 0x50 -and $sig[1] -eq 0x4B } catch { }
    if (-not $ok) { Set-Status 'That file is not an APK. Choose the Cocoon .apk file.' $C.Bad; return }
    $state.Apk = $f; $apkLbl.Text = [IO.Path]::GetFileName($f); $apkLbl.ForeColor = $C.Text
    Set-Status 'Ready to build. This takes about 7 minutes the first time.'; Refresh-Ui
}
$choose.Add_Click({
    $dlg = New-Object Windows.Forms.OpenFileDialog
    $dlg.Title = 'Choose your Cocoon .apk'; $dlg.Filter = 'Android app (*.apk)|*.apk|All files (*.*)|*.*'
    if ($dlg.ShowDialog($form) -eq 'OK') { Select-Apk $dlg.FileName }
})
# Dropping the APK on the window chooses it too.
$form.AllowDrop = $true
$form.Add_DragEnter({ if ($_.Data.GetDataPresent([Windows.Forms.DataFormats]::FileDrop) -and -not $state.Building) { $_.Effect = 'Copy' } })
$form.Add_DragDrop({ $files = $_.Data.GetData([Windows.Forms.DataFormats]::FileDrop); if ($files) { Select-Apk $files[0] } })
$openDir.Add_Click({ Start-Process explorer.exe $PSScriptRoot })
$start.Add_Click({
    Start-Process -FilePath (Join-Path $PSScriptRoot 'Cocoon.bat') -WorkingDirectory $PSScriptRoot -WindowStyle Minimized
    Set-Status 'Starting Cocoon... (its window opens in a few seconds)' $C.Accent
})
$build.Add_Click({
    New-Item -ItemType Directory -Force -Path (Join-Path $PSScriptRoot 'build') | Out-Null
    $state.LogPath = Join-Path $PSScriptRoot 'build\builder-log.txt'
    Set-Content -LiteralPath $state.LogPath -Value '' -Encoding ascii
    $state.LogPos = 0; $state.Weight = 0; $state.Tail = ''; $log.Clear(); $state.Building = $true
    $gw = Join-Path $PSScriptRoot 'gradlew.bat'
    $cmdArgs = '/s /c ""' + $gw + '" --console=plain translate :host:launcher "-Pcocoon.apk=' + $state.Apk + '" > "' + $state.LogPath + '" 2>&1"'
    $state.Proc = Start-Process -FilePath cmd.exe -ArgumentList $cmdArgs -WorkingDirectory $PSScriptRoot -WindowStyle Hidden -PassThru
    $null = $state.Proc.Handle   # keeps the exit code readable after it exits
    Set-Progress 0.01; Set-Status 'Getting the build tools ready (downloads them the first time)...'
    Refresh-Ui; $timer.Start()
})

$timer = New-Object Windows.Forms.Timer
$timer.Interval = 300
$timer.Add_Tick({
    try {
        $fs = [IO.File]::Open($state.LogPath, 'Open', 'Read', 'ReadWrite')
        if ($fs.Length -gt $state.LogPos) {
            [void]$fs.Seek($state.LogPos, 'Begin')
            $buf = New-Object byte[] ($fs.Length - $state.LogPos); $n = $fs.Read($buf, 0, $buf.Length); $state.LogPos += $n
            $text = $state.Tail + [Text.Encoding]::UTF8.GetString($buf, 0, $n)
            $lines = $text -split "`r?`n"; $state.Tail = $lines[-1]
            foreach ($line in $lines[0..($lines.Count - 2)]) {
                if ($line -match '^> Task (\S+)') {
                    $task = $Matches[1]; $state.Weight += (Weight $task)
                    Set-Progress ([Math]::Min(0.97, [double]$state.Weight / $totalWeight))
                    $f = Friendly $task; if ($f) { Set-Status "$f..." }
                }
                if ($line.Trim()) { $log.AppendText($line + "`r`n") }
            }
        }
        $fs.Close()
    } catch { }
    if ($state.Proc -and $state.Proc.HasExited) {
        $timer.Stop(); $state.Building = $false
        if ($state.Proc.ExitCode -eq 0 -and (Test-Built)) {
            Set-Progress 1; Set-Status "$Check  Done! Click Start Cocoon." $C.Accent
        } else {
            Set-Status "$Cross  The build stopped. Click Show details to see why." $C.Bad
            if (-not $log.Visible) { $log.Visible = $true; $form.ClientSize = New-Object Drawing.Size(600, $BigH); $details.Text = 'Hide details' }
        }
        Refresh-Ui
    }
})
$form.Add_FormClosing({
    if ($state.Building) {
        $r = [Windows.Forms.MessageBox]::Show($form, 'A build is running. Stop it and close?', 'Cocoon for Windows', 'YesNo', 'Question')
        if ($r -ne 'Yes') { $_.Cancel = $true; return }
        & taskkill /T /F /PID $state.Proc.Id 2>$null | Out-Null
    }
})
# Dark title bar, like the rest of the window (Windows 10 20H1 and later; ignored elsewhere).
Add-Type -Namespace Cocoon -Name Dwm -MemberDefinition '[DllImport("dwmapi.dll")] public static extern int DwmSetWindowAttribute(IntPtr hwnd, int attr, ref int value, int size);'
$form.Add_HandleCreated({ $on = 1; [void][Cocoon.Dwm]::DwmSetWindowAttribute($form.Handle, 20, [ref]$on, 4) })
$form.Add_Shown({
    Check-Needs
    if ($Apk -and -not $state.Building) { Select-Apk $Apk }
})
[void]$form.ShowDialog()
