Add-Type -AssemblyName System.Windows.Forms
Add-Type -AssemblyName System.Drawing

# ---------- 单实例：已有窗口时，把它居中置前，本进程退出 ----------
Add-Type -MemberDefinition @'
[DllImport("user32.dll")] public static extern bool EnumWindows(EnumWindowsProc cb, IntPtr lp);
public delegate bool EnumWindowsProc(IntPtr h, IntPtr lp);
[DllImport("user32.dll")] public static extern bool IsWindowVisible(IntPtr h);
[DllImport("user32.dll")] public static extern int GetWindowText(IntPtr h, System.Text.StringBuilder t, int n);
[DllImport("user32.dll")] public static extern bool GetWindowRect(IntPtr h, out RECT r);
[DllImport("user32.dll")] public static extern bool MoveWindow(IntPtr h, int x, int y, int w, int ht, bool repaint);
[DllImport("user32.dll")] public static extern bool SetForegroundWindow(IntPtr h);
[DllImport("user32.dll")] public static extern bool ShowWindow(IntPtr h, int cmd);
[DllImport("user32.dll")] public static extern bool ShowWindowAsync(IntPtr h, int cmd);
[DllImport("user32.dll")] public static extern bool IsIconic(IntPtr h);
public struct RECT { public int Left; public int Top; public int Right; public int Bottom; }
'@ -Name U32 -Namespace Native

$createdNew = $false
$mutex = $null
try {
    $mutex = New-Object System.Threading.Mutex($true, 'Local\XiaozeHelperGui', [ref]$createdNew)
} catch [System.Threading.AbandonedMutexException] {
    $createdNew = $true   # previous instance died without releasing; we own it now
}
if (-not $createdNew) {
    $script:found = [IntPtr]::Zero
    $title = [string]([char]0x5C0F) + [char]0x6CFD + [char]0x52A9 + [char]0x624B   # window title
    $cb = {
        param($h, $lp)
        if ([Native.U32]::IsWindowVisible($h)) {
            $sb = New-Object System.Text.StringBuilder 256
            [void][Native.U32]::GetWindowText($h, $sb, 256)
            if ($sb.ToString() -eq $title) { $script:found = $h; return $false }
        }
        return $true
    }
    $del = [Native.U32+EnumWindowsProc]$cb
    [void][Native.U32]::EnumWindows($del, [IntPtr]::Zero)
    if ($script:found -ne [IntPtr]::Zero) {
        # restore first (async + wait until really not iconic), then move to screen center
        [void][Native.U32]::ShowWindowAsync($script:found, 9)      # SW_RESTORE
        for ($i = 0; $i -lt 10 -and [Native.U32]::IsIconic($script:found); $i++) {
            Start-Sleep -Milliseconds 100
        }
        if ([Native.U32]::IsIconic($script:found)) {
            [void][Native.U32]::ShowWindow($script:found, 9)
            Start-Sleep -Milliseconds 200
        }
        $r = New-Object Native.U32+RECT
        [void][Native.U32]::GetWindowRect($script:found, [ref]$r)
        $wa = [System.Windows.Forms.Screen]::PrimaryScreen.WorkingArea
        $x = $wa.Left + [int](($wa.Width - ($r.Right - $r.Left)) / 2)
        $y = $wa.Top + [int](($wa.Height - ($r.Bottom - $r.Top)) / 2)
        [void][Native.U32]::MoveWindow($script:found, $x, $y, $r.Right - $r.Left, $r.Bottom - $r.Top, $true)
        [void][Native.U32]::SetForegroundWindow($script:found)
    }
    exit
}

$script:busy = $false

# ---------- 窗体 ----------
$form = New-Object System.Windows.Forms.Form
$form.Text = '小泽助手'
$form.Size = New-Object System.Drawing.Size(460, 420)
$form.StartPosition = 'CenterScreen'
$form.FormBorderStyle = 'FixedSingle'
$form.MaximizeBox = $false
$form.BackColor = [System.Drawing.Color]::FromArgb(28, 30, 38)
try {
    $form.Icon = [System.Drawing.Icon]::ExtractAssociatedIcon("$PSScriptRoot\wxyd-niu-art2.ico")
} catch { }

# ---------- 标题 ----------
$title = New-Object System.Windows.Forms.Label
$title.Text = '小泽助手'
$title.ForeColor = [System.Drawing.Color]::White
$title.Font = New-Object System.Drawing.Font('Microsoft YaHei UI', 15, [System.Drawing.FontStyle]::Bold)
$title.AutoSize = $true
$title.Location = New-Object System.Drawing.Point(24, 14)
$form.Controls.Add($title)

# ---------- 状态灯 ----------
function New-StatusRow([int]$y, [string]$text) {
    $dot = New-Object System.Windows.Forms.Label
    $dot.Text = '●'
    $dot.Font = New-Object System.Drawing.Font('Segoe UI', 12)
    $dot.ForeColor = [System.Drawing.Color]::DimGray
    $dot.Location = New-Object System.Drawing.Point(30, $y)
    $dot.AutoSize = $true
    $form.Controls.Add($dot)
    $label = New-Object System.Windows.Forms.Label
    $label.Text = $text
    $label.ForeColor = [System.Drawing.Color]::Gainsboro
    $label.Font = New-Object System.Drawing.Font('Microsoft YaHei UI', 10)
    $label.Location = New-Object System.Drawing.Point(56, ($y + 2))
    $label.AutoSize = $true
    $form.Controls.Add($label)
    return @($dot, $label)
}
$rows = @()
$rows += , (New-StatusRow 62 'MySQL (3306)')
$rows += , (New-StatusRow 92 '应用 (8090)')
$rows += , (New-StatusRow 122 '公网隧道 wxyd.us.ci')

# ---------- 加载转圈（后台检测期间显示） ----------
$spinner = New-Object System.Windows.Forms.ProgressBar
$spinner.Style = 'Marquee'
$spinner.MarqueeAnimationSpeed = 30
$spinner.Size = New-Object System.Drawing.Size(396, 10)
$spinner.Location = New-Object System.Drawing.Point(30, 148)
$spinner.Visible = $true
$form.Controls.Add($spinner)

# ---------- 按钮 ----------
function New-BigButton([string]$text, [System.Drawing.Color]$back, [int]$x) {
    $b = New-Object System.Windows.Forms.Button
    $b.Text = $text
    $b.Font = New-Object System.Drawing.Font('Microsoft YaHei UI', 12, [System.Drawing.FontStyle]::Bold)
    $b.Size = New-Object System.Drawing.Size(190, 52)
    $b.Location = New-Object System.Drawing.Point($x, 168)
    $b.FlatStyle = 'Flat'
    $b.FlatAppearance.BorderSize = 0
    $b.BackColor = $back
    $b.ForeColor = [System.Drawing.Color]::White
    $b.Cursor = 'Hand'
    $form.Controls.Add($b)
    return $b
}
$btnStart = New-BigButton '开 机' ([System.Drawing.Color]::FromArgb(46, 160, 100)) 30
$btnStop  = New-BigButton '关 机' ([System.Drawing.Color]::FromArgb(190, 70, 70)) 236

# ---------- 日志 ----------
$log = New-Object System.Windows.Forms.TextBox
$log.Multiline = $true
$log.ReadOnly = $true
$log.ScrollBars = 'Vertical'
$log.Size = New-Object System.Drawing.Size(396, 140)
$log.Location = New-Object System.Drawing.Point(30, 236)
$log.BackColor = [System.Drawing.Color]::FromArgb(20, 22, 28)
$log.ForeColor = [System.Drawing.Color]::Silver
$log.Font = New-Object System.Drawing.Font('Consolas', 9)
$form.Controls.Add($log)

function Write-Log([string]$msg) {
    $log.AppendText("[$(Get-Date -Format 'HH:mm:ss')] $msg`r`n")
}

# ---------- 后台状态检测（不阻塞 UI，转圈等待） ----------
function Test-PortUI([int]$port) {
    try {
        $c = New-Object System.Net.Sockets.TcpClient
        $r = $c.BeginConnect('127.0.0.1', $port, $null, $null)
        $ok = $r.AsyncWaitHandle.WaitOne(1200, $false)
        $c.Close()
        return $ok
    } catch { return $false }
}

$checkScript = {
    param($ht, $withPublic)
    function Test-PortBg([int]$port) {
        try {
            $c = New-Object System.Net.Sockets.TcpClient
            $r = $c.BeginConnect('127.0.0.1', $port, $null, $null)
            $ok = $r.AsyncWaitHandle.WaitOne(1200, $false)
            $c.Close()
            return $ok
        } catch { return $false }
    }
    $ht.mysql = Test-PortBg 3306
    $ht.app = Test-PortBg 8090
    if ($withPublic) {
        try {
            $req = [System.Net.HttpWebRequest]::Create('https://wxyd.us.ci/api/')
            $req.Timeout = 3000
            $req.ReadWriteTimeout = 3000
            $resp = $req.GetResponse()
            $resp.Close()
            $ht.pub = ($resp.StatusCode -eq 'OK')
        } catch { $ht.pub = $false }
    }
    $ht.done = $true
}

$state = [hashtable]::Synchronized(@{ mysql = $null; app = $null; pub = $null; done = $false })
$script:checkPs = $null

function Start-Check {
    param([switch]$WithPublic)
    $state.mysql = $null
    $state.app = $null
    if ($WithPublic) { $state.pub = $null }   # 轻量刷新保留上次公网结果，避免「一直检测中」
    $spinner.Visible = $true
    $script:checkPs = [powershell]::Create()
    [void]$script:checkPs.AddScript($checkScript).AddArgument($state).AddArgument([bool]$WithPublic)
    [void]$script:checkPs.BeginInvoke()
}

function Set-Dot([int]$row, $value) {
    if ($value -eq $null) { $rows[$row][0].ForeColor = [System.Drawing.Color]::DimGray }
    elseif ($value) { $rows[$row][0].ForeColor = [System.Drawing.Color]::LimeGreen }
    else { $rows[$row][0].ForeColor = [System.Drawing.Color]::Firebrick }
}

# 按钮随状态同步：检测中两个按钮都置灰；已开机=>「已开机」灰+关机可点；未开机=>「开机」绿+关机灰
function Sync-PowerButton {
    if ($script:busy) { return }
    if (-not $state.done) {
        $btnStart.Text = '检测中...'
        $btnStart.Enabled = $false
        $btnStart.BackColor = [System.Drawing.Color]::FromArgb(90, 98, 110)
        $btnStart.ForeColor = [System.Drawing.Color]::Gainsboro
        $btnStart.Cursor = 'No'
        $btnStop.Enabled = $false
        return
    }
    if ($state.app) {
        $btnStart.Text = '已开机'
        $btnStart.Enabled = $false
        $btnStart.BackColor = [System.Drawing.Color]::FromArgb(90, 98, 110)
        $btnStart.ForeColor = [System.Drawing.Color]::Gainsboro
        $btnStart.Cursor = 'No'
        $btnStop.Enabled = $true
    } else {
        $btnStart.Text = '开 机'
        $btnStart.Enabled = $true
        $btnStart.BackColor = [System.Drawing.Color]::FromArgb(46, 160, 100)
        $btnStart.ForeColor = [System.Drawing.Color]::White
        $btnStart.Cursor = 'Hand'
        $btnStop.Enabled = $false
    }
}

# ---------- 开机 ----------
$btnStart.Add_Click({
    if ($script:busy) { return }
    if (-not $btnStart.Enabled) { return }        # 防重复点击
    $script:busy = $true
    $btnStart.Enabled = $false
    $btnStop.Enabled = $false
    try {
        Write-Log '启动 WSL 保活窗口(最小化)...'
        Start-Process -FilePath 'wsl.exe' -ArgumentList '-d', 'Ubuntu', '-e', 'bash', '-c', 'exec sleep infinity' -WindowStyle Minimized
        Write-Log '等待 MySQL(WSL systemd 自启)...'
        $ok = $false
        foreach ($i in 1..60) {
            if (Test-PortUI 3306) { $ok = $true; break }
            [System.Windows.Forms.Application]::DoEvents()
            Start-Sleep -Seconds 6
        }
        if (-not $ok) { Write-Log '[失败] MySQL 180s 未就绪'; return }
        Write-Log 'MySQL 已就绪, 启动应用(start.sh)...'
        $out = & wsl.exe -d Ubuntu -e bash -c '/apps/project/wxyd/start.sh; sleep 5' 2>&1
        $out | ForEach-Object { Write-Log ("  " + $_) }
        Write-Log '等待应用就绪...'
        $ok = $false
        foreach ($i in 1..36) {
            if (Test-PortUI 8090) { $ok = $true; break }
            [System.Windows.Forms.Application]::DoEvents()
            Start-Sleep -Seconds 5
        }
        if ($ok) {
            Write-Log '启动完成! 检测公网并打开小泽助手页面...'
            Start-Check -WithPublic
            Start-Process 'https://wxyd.us.ci/api/'
        } else {
            Write-Log '[失败] 应用 3min 未就绪, 查 WSL 内 /apps/project/wxyd/nohup.out'
        }
    } finally {
        $script:busy = $false
        Sync-PowerButton
    }
})

# ---------- 关机 ----------
$btnStop.Add_Click({
    if ($script:busy) { return }
    if (-not $btnStop.Enabled) { return }         # 防重复点击（检测中/未开机时置灰）
    $r = [System.Windows.Forms.MessageBox]::Show('确认关机？将停止应用并关闭 WSL（MySQL、隧道全部停止）。', '确认', 'YesNo', 'Warning')
    if ($r -ne 'Yes') { return }
    $script:busy = $true
    $btnStart.Enabled = $false
    $btnStop.Enabled = $false
    try {
        Write-Log '停止应用...'
        & wsl.exe -d Ubuntu -e bash -c "pkill -f 'app-1.0.0.jar' || true" | Out-Null
        Write-Log '关闭 WSL(含 MySQL/隧道/保活)...'
        & wsl.exe --shutdown
        Start-Sleep -Seconds 3
        Write-Log '已全部关机。'
    } finally {
        $script:busy = $false
        Start-Check
    }
})

# ---------- UI 定时器：150ms 渲染检测结果（含转圈动画由 Marquee 自带） ----------
$uiTimer = New-Object System.Windows.Forms.Timer
$uiTimer.Interval = 150
$uiTimer.Add_Tick({
    if ($state.done) {
        $spinner.Visible = $false
        Set-Dot 0 $state.mysql
        Set-Dot 1 $state.app
        Set-Dot 2 $state.pub
        Sync-PowerButton
    }
})
$uiTimer.Start()

# 4s 周期刷新（只在空闲且无进行中检测时发起轻量检测：mysql+app）
$refreshTimer = New-Object System.Windows.Forms.Timer
$refreshTimer.Interval = 4000
$refreshTimer.Add_Tick({
    if (-not $script:busy -and $state.done -and -not $spinner.Visible) {
        Start-Check
    }
})
$refreshTimer.Start()

Start-Check -WithPublic
Write-Log '状态检测中...'
[System.Windows.Forms.Application]::Run($form)
