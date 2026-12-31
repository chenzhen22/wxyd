Add-Type -AssemblyName System.Windows.Forms
Add-Type -AssemblyName System.Drawing

# ---------- 单实例：再次启动时发信号让已有窗口弹出居中，本进程退出 ----------
$createdNew = $false
$mutex = $null
try {
    $mutex = New-Object System.Threading.Mutex($true, 'Local\XiaozeHelperGui', [ref]$createdNew)
} catch [System.Threading.AbandonedMutexException] {
    $createdNew = $true
}
$showEventName = 'Local\XiaozeHelperGuiShow'
if (-not $createdNew) {
    # 通知已运行实例显示并居中窗口，然后本进程退出
    try {
        $evt = New-Object System.Threading.EventWaitHandle($false, [System.Threading.EventResetMode]::AutoReset, $showEventName)
        [void]$evt.Set()
        $evt.Dispose()
    } catch { }
    exit
}
$showEvent = $null
try {
    $showEvent = New-Object System.Threading.EventWaitHandle($false, [System.Threading.EventResetMode]::AutoReset, $showEventName)
} catch { }

# 兼容公网 HTTPS 健康检查（PowerShell 5 默认可能不走 TLS1.2）
try {
    [System.Net.ServicePointManager]::SecurityProtocol = [System.Net.SecurityProtocolType]::Tls12
} catch { }

# ---------- WSL 保活防闲置回收 ----------
# WSL 在最后一个客户端会话退出约 60 秒后回收整个 VM（systemd 后台服务不算活动）。
# 拉起独立保活脚本：仅当 vmmem 存在（VM 活着）时挂住 30 秒会话，绝不唤醒已关机的 WSL。
# 幂等：已有 wxyd-keepalive 进程则跳过。
try {
    $kaRunning = Get-CimInstance Win32_Process -Filter "Name='powershell.exe'" |
        Where-Object { $_.CommandLine -like '*wxyd-keepalive.ps1*' }
    if (-not $kaRunning) {
        Start-Process -WindowStyle Hidden -FilePath "powershell.exe" -ArgumentList `
            '-NoProfile', '-WindowStyle', 'Hidden', '-ExecutionPolicy', 'Bypass', `
            '-File', '"D:\GIT\wxyd\scripts\wxyd-keepalive.ps1"'
    }
} catch { }

$script:realExit = $false
$script:listenerOk = $false
$script:listenerError = ''
$script:webView2Ok = $false
$script:webView2Error = ''
$script:webReady = $false
$script:startAppUp = $false

# ---------- 任务栏独立 AppUserModelID：避免任务栏图标/归组跟随宿主 powershell.exe ----------
if (-not ('XiaozeNative.Shell32' -as [type])) {
    try {
        Add-Type -Namespace XiaozeNative -Name Shell32 -MemberDefinition @'
[DllImport("shell32.dll")]
public static extern void SetCurrentProcessExplicitAppUserModelID(string AppID);
'@
    } catch { }
}
try {
    # 必须在第一个窗口显示之前调用
    [XiaozeNative.Shell32]::SetCurrentProcessExplicitAppUserModelID('Xiaoze.Helper.Console')
} catch { }

# ---------- 共享状态（主线程 / HttpListener Runspace / Job Worker Runspace 共用） ----------
# jobs: 任务表；busy: 单任务串行标志；pendingJob: 待执行任务；queueEvent: 唤醒 worker
# navigateTarget: 后台任务请求 UI 线程导航的目标（'ops' | 'offline'）
# pubUp/pubAt: 公网健康检查缓存（30s）
$script:jobs = [hashtable]::Synchronized(@{})
$script:jobBusy = $false
$script:state = [hashtable]::Synchronized(@{
    jobs           = $script:jobs
    busy           = $false
    lock           = (New-Object System.Object)
    pendingJob     = $null
    queueEvent     = (New-Object System.Threading.AutoResetEvent($false))
    navigateTarget = $null
    pubUp          = $false
    pubAt          = [DateTime]::MinValue
    # wslOff=true 表示已关机：状态轮询不再调用 wsl.exe，避免把刚关掉的 WSL 又唤醒
    wslOff         = $false
    stop           = $false
})

# ---------- 离线页 HTML（GET /offline 返回，同源无需 CORS） ----------
$offlineHtml = @'
<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>小泽助手未开机</title>
<style>
  * { box-sizing: border-box; }
  html, body { height: 100%; margin: 0; }
  body {
    background: radial-gradient(circle at 50% 20%, #262a36 0%, #1c1e26 55%, #14161c 100%);
    color: #e8eaf0;
    font-family: "Microsoft YaHei UI", "Segoe UI", "PingFang SC", sans-serif;
    display: flex; align-items: center; justify-content: center;
  }
  .wrap { width: 520px; max-width: 92vw; text-align: center; padding: 24px; }
  .badge {
    display: inline-block; padding: 4px 14px; border-radius: 999px;
    background: rgba(255, 255, 255, .06); color: #9aa3b5; font-size: 12px; letter-spacing: 2px;
  }
  h1 { font-size: 28px; margin: 18px 0 8px; font-weight: 700; }
  .sub { color: #8b93a7; font-size: 14px; margin: 0 0 26px; }
  .lights { display: flex; justify-content: center; gap: 22px; margin-bottom: 28px; }
  .light { display: flex; align-items: center; gap: 7px; color: #b9c0d0; font-size: 13px; }
  .dot {
    width: 10px; height: 10px; border-radius: 50%; background: #4a5060;
    box-shadow: 0 0 0 3px rgba(255, 255, 255, .04); transition: all .25s;
  }
  .dot.on { background: #3ddc84; box-shadow: 0 0 10px rgba(61, 220, 132, .65); }
  .dot.off { background: #d9534f; box-shadow: 0 0 10px rgba(217, 83, 79, .5); }
  .btn {
    width: 220px; height: 58px; border: 0; border-radius: 12px; cursor: pointer;
    background: linear-gradient(180deg, #34b37a, #2a9d68);
    color: #fff; font-size: 20px; font-weight: 700; letter-spacing: 6px;
    font-family: inherit; transition: transform .12s, filter .2s;
  }
  .btn:hover { filter: brightness(1.08); }
  .btn:active { transform: scale(.97); }
  .btn:disabled { background: #4a5060; color: #aab0bf; cursor: not-allowed; filter: none; }
  .msg { min-height: 22px; margin-top: 16px; font-size: 13px; color: #9aa3b5; }
  .msg.ok { color: #3ddc84; }
  .msg.err { color: #ff7b72; }
  .job { display: none; margin-top: 22px; text-align: left; }
  .job-head { display: flex; justify-content: space-between; font-size: 13px; color: #c9d0df; margin-bottom: 8px; }
  .bar { height: 8px; border-radius: 999px; background: rgba(255, 255, 255, .08); overflow: hidden; }
  .bar-fill { height: 100%; width: 0%; border-radius: 999px; background: linear-gradient(90deg, #2a9d68, #3ddc84); transition: width .3s; }
  .log {
    margin: 12px 0 0; padding: 12px; height: 190px; overflow: auto; border-radius: 10px;
    background: #14161c; border: 1px solid rgba(255, 255, 255, .07);
    color: #aab4c8; font-family: Consolas, "Courier New", monospace; font-size: 12px;
    line-height: 1.55; white-space: pre-wrap; word-break: break-all;
  }
</style>
</head>
<body>
<div class="wrap">
  <div class="badge">XIAOZE HELPER</div>
  <h1>小泽助手未开机</h1>
  <p class="sub">应用服务未启动，点击下方按钮一键开机（WSL 保活 → MySQL → 应用 → 公网）</p>
  <div class="lights">
    <div class="light"><span class="dot" id="dot-mysql"></span>MySQL (3306)</div>
    <div class="light"><span class="dot" id="dot-app"></span>应用 (8090)</div>
    <div class="light"><span class="dot" id="dot-pub"></span>公网隧道 wxyd.us.ci</div>
  </div>
  <button id="btn-start" class="btn">开 机</button>
  <div id="msg" class="msg"></div>
  <div id="job" class="job">
    <div class="job-head"><span id="job-stage">准备中</span><span id="job-progress">0%</span></div>
    <div class="bar"><div id="bar-fill" class="bar-fill"></div></div>
    <pre id="job-log" class="log"></pre>
  </div>
</div>
<script>
(function () {
  var btn = document.getElementById('btn-start');
  var jobBox = document.getElementById('job');
  var stageEl = document.getElementById('job-stage');
  var progEl = document.getElementById('job-progress');
  var fillEl = document.getElementById('bar-fill');
  var logEl = document.getElementById('job-log');
  var msgEl = document.getElementById('msg');
  var busy = false;

  function setLight(id, v) {
    var el = document.getElementById(id);
    el.className = 'dot' + (v === true ? ' on' : (v === false ? ' off' : ''));
  }

  function refreshStatus() {
    fetch('/shell/status', { cache: 'no-store' })
      .then(function (r) { return r.json(); })
      .then(function (d) {
        setLight('dot-mysql', d.mysqlUp);
        setLight('dot-app', d.appUp);
        setLight('dot-pub', d.pubUp);
      })
      .catch(function () {
        setLight('dot-mysql', null);
        setLight('dot-app', null);
        setLight('dot-pub', null);
      });
  }

  function renderJob(j) {
    stageEl.textContent = j.stage || '';
    progEl.textContent = (j.progress || 0) + '%';
    fillEl.style.width = (j.progress || 0) + '%';
    logEl.textContent = j.log || '';
    logEl.scrollTop = logEl.scrollHeight;
  }

  function pollJob(jobId) {
    fetch('/shell/job/status?jobId=' + encodeURIComponent(jobId), { cache: 'no-store' })
      .then(function (r) { return r.json(); })
      .then(function (j) {
        renderJob(j);
        if (j.state === 'running') {
          setTimeout(function () { pollJob(jobId); }, 1000);
          return;
        }
        busy = false;
        if (j.state === 'success') {
          msgEl.className = 'msg ok';
          msgEl.textContent = '开机成功，正在进入运维管理台...';
        } else {
          btn.disabled = false;
          msgEl.className = 'msg err';
          msgEl.textContent = '开机失败（' + (j.stage || '') + '），请查看上方日志或 WSL 内 nohup.out';
        }
      })
      .catch(function () {
        setTimeout(function () { pollJob(jobId); }, 1500);
      });
  }

  btn.addEventListener('click', function () {
    if (busy) { return; }
    busy = true;
    btn.disabled = true;
    msgEl.className = 'msg';
    msgEl.textContent = '正在下发开机任务...';
    fetch('/shell/power/start', { method: 'POST' })
      .then(function (r) {
        return r.json().then(function (d) { return { status: r.status, data: d }; });
      })
      .then(function (res) {
        if (res.status === 200 && res.data && res.data.accepted) {
          jobBox.style.display = 'block';
          msgEl.textContent = '';
          pollJob(res.data.jobId);
        } else {
          busy = false;
          btn.disabled = false;
          msgEl.className = 'msg err';
          msgEl.textContent = (res.data && res.data.error) ? res.data.error : '任务下发失败';
        }
      })
      .catch(function (e) {
        busy = false;
        btn.disabled = false;
        msgEl.className = 'msg err';
        msgEl.textContent = '无法连接本地控制通道：' + e;
      });
  });

  refreshStatus();
  setInterval(refreshStatus, 4000);
})();
</script>
</body>
</html>
'@

# ---------- Job Worker 脚本（独立 Runspace 顺序执行任务） ----------
$workerScript = {
    param($state)

    # WSL 输出为 UTF-8，统一按 UTF-8 解码原生命令输出（避免中文日志乱码）
    try { [Console]::OutputEncoding = [System.Text.Encoding]::UTF8 } catch { }

    function Set-JobFields($job, [hashtable]$fields) {
        [System.Threading.Monitor]::Enter($state.lock)
        try {
            foreach ($k in $fields.Keys) { $job[$k] = $fields[$k] }
        } finally {
            [System.Threading.Monitor]::Exit($state.lock)
        }
    }

    function Add-JobLog($job, $text) {
        if ($null -eq $text) { return }
        $s = [string]$text
        [System.Threading.Monitor]::Enter($state.lock)
        try {
            $lines = $job['_lines']
            foreach ($ln in ($s -split "`r?`n")) { [void]$lines.Add($ln) }
            # 只保留尾部约 200 行
            while ($lines.Count -gt 200) { $lines.RemoveAt(0) }
            $job['log'] = ($lines -join "`n")
        } finally {
            [System.Threading.Monitor]::Exit($state.lock)
        }
    }

    function Set-Stage($job, [string]$stage, [int]$progress) {
        Set-JobFields $job @{ stage = $stage; progress = $progress }
    }

    function Fail-Job($job, [string]$msg) {
        Add-JobLog $job ("[失败] " + $msg)
        Set-JobFields $job @{ state = 'failed'; endedAt = (Get-Date).ToString('o') }
    }

    function Set-Navigate([string]$target) {
        [System.Threading.Monitor]::Enter($state.lock)
        try { $state.navigateTarget = $target } finally { [System.Threading.Monitor]::Exit($state.lock) }
    }

    function Test-Port([int]$port) {
        try {
            $c = New-Object System.Net.Sockets.TcpClient
            $r = $c.BeginConnect('127.0.0.1', $port, $null, $null)
            $ok = $r.AsyncWaitHandle.WaitOne(1200, $false)
            if ($ok) { try { $c.EndConnect($r) } catch { $ok = $false } }
            $c.Close()
            return $ok
        } catch { return $false }
    }

    function Test-Health([int]$timeoutMs) {
        try {
            $req = [System.Net.HttpWebRequest]::Create('http://127.0.0.1:8090/api/actuator/health')
            $req.Timeout = $timeoutMs
            $req.ReadWriteTimeout = $timeoutMs
            $req.AllowAutoRedirect = $false
            $resp = $req.GetResponse()
            $code = [int]$resp.StatusCode
            $resp.Close()
            return ($code -eq 200)
        } catch { return $false }
    }

    # 通过 base64 传递 bash 脚本，规避 PowerShell 5 调 wsl.exe 的引号转义问题；输出逐行写入 job.log
    function Invoke-WslBash($job, [string]$bash) {
        $b64 = [Convert]::ToBase64String([System.Text.Encoding]::UTF8.GetBytes($bash))
        $cmd = "echo $b64 | base64 -d | bash"
        & wsl.exe -d Ubuntu -e bash -c $cmd 2>&1 | ForEach-Object {
            Add-JobLog $job ("  " + [string]$_)
        }
        return $LASTEXITCODE
    }

    function Start-Keeper($job) {
        # 用 systemd 瞬时单元运行保活进程（挂在 WSL 的 PID 1 下）：
        # 不弹 wsl.exe 窗口，也不会因 wsl.exe 会话退出而被回收
        $bash = 'systemctl reset-failed wxyd-keeper >/dev/null 2>&1; ' +
                'systemd-run --unit=wxyd-keeper --description="wxyd WSL keeper" /bin/sleep infinity >/dev/null 2>&1; ' +
                'sleep 1; echo "keeper: $(systemctl is-active wxyd-keeper)"'
        return (Invoke-WslBash $job $bash)
    }

    function Wait-Health {
        param($job, [int]$timeoutSec, [int]$pFrom, [int]$pTo)
        $start = Get-Date
        $deadline = $start.AddSeconds($timeoutSec)
        $lastTick = $start
        while ((Get-Date) -lt $deadline) {
            if (Test-Health 2000) { return $true }
            $el = ((Get-Date) - $start).TotalSeconds
            $p = [int]($pFrom + ($pTo - $pFrom) * [Math]::Min(1.0, $el / $timeoutSec))
            Set-JobFields $job @{ progress = $p }
            if (((Get-Date) - $lastTick).TotalSeconds -ge 15) {
                Add-JobLog $job ("  ...健康检查中 (" + [int]$el + "s)")
                $lastTick = Get-Date
            }
            Start-Sleep -Seconds 2
        }
        return $false
    }

    # Windows 侧 mvn 构建，逐行输出到 job.log
    function Invoke-Maven($job, [string]$root) {
        $psi = New-Object System.Diagnostics.ProcessStartInfo
        $psi.FileName = 'cmd.exe'
        $psi.Arguments = '/c mvn -pl app clean package -DskipTests 2>&1'
        $psi.WorkingDirectory = $root
        $psi.UseShellExecute = $false
        $psi.RedirectStandardOutput = $true
        $psi.RedirectStandardError = $false
        $psi.RedirectStandardInput = $false
        $psi.CreateNoWindow = $true
        try {
            $psi.StandardOutputEncoding = [System.Text.Encoding]::Default
        } catch { }
        try {
            $p = [System.Diagnostics.Process]::Start($psi)
        } catch {
            Add-JobLog $job ("[错误] 无法启动 mvn: " + $_.Exception.Message)
            return 1
        }
        $reader = $p.StandardOutput
        while ($null -ne ($line = $reader.ReadLine())) {
            Add-JobLog $job ("  " + $line)
        }
        $p.WaitForExit()
        return $p.ExitCode
    }

    # 核心回滚逻辑：备份 jar 覆盖 + start.sh + 健康检查
    function Invoke-RollbackCore {
        param($job, [string]$fileName)
        $fileName = ($fileName -replace '.*/', '')
        if ([string]::IsNullOrWhiteSpace($fileName)) {
            Add-JobLog $job '[回滚] 未指定版本，选择 releases 最新备份...'
            $bash = 'ls -1t /apps/project/wxyd/releases/app-1.0.0-*.jar 2>/dev/null | head -n 1'
            $b64 = [Convert]::ToBase64String([System.Text.Encoding]::UTF8.GetBytes($bash))
            $out = & wsl.exe -d Ubuntu -e bash -c "echo $b64 | base64 -d | bash" 2>$null
            $latest = ''
            foreach ($ln in @($out)) {
                $s = ([string]$ln).Trim()
                if ($s) { $latest = $s; break }
            }
            if ($latest) { $fileName = ($latest -split '/')[-1] }
        }
        if ([string]::IsNullOrWhiteSpace($fileName)) {
            Add-JobLog $job '[回滚] 没有可用备份文件'
            return $false
        }
        Add-JobLog $job ("[回滚] 使用版本: " + $fileName)
        $bash = 'set -e; f=/apps/project/wxyd/releases/' + $fileName + '; if [ ! -f "$f" ]; then echo "备份文件不存在: $f"; exit 1; fi; cp "$f" /apps/project/wxyd/app-1.0.0.jar; echo "已恢复 jar: ' + $fileName + '"; /apps/project/wxyd/start.sh; sleep 5'
        $exit = Invoke-WslBash $job $bash
        if ($exit -ne 0) {
            Add-JobLog $job ("[回滚] 恢复/重启失败，退出码 " + $exit)
            return $false
        }
        Add-JobLog $job '[回滚] 等待健康检查...'
        return (Wait-Health $job 90 75 95)
    }

    # ---------- 开机任务 ----------
    function Invoke-PowerStart($job) {
        [System.Threading.Monitor]::Enter($state.lock)
        try { $state.wslOff = $false } finally { [System.Threading.Monitor]::Exit($state.lock) }
        Set-Stage $job '启动 WSL 保活' 5
        Add-JobLog $job '启动 WSL 保活(后台运行，无窗口)...'
        try {
            $kc = Start-Keeper $job
            if ($kc -ne 0) { Add-JobLog $job ("[警告] 保活启动退出码 " + $kc) }
        } catch { Add-JobLog $job ("[警告] 保活启动失败: " + $_.Exception.Message) }

        Set-Stage $job '等待 MySQL' 10
        Add-JobLog $job '等待 MySQL(3306) 就绪...'
        $deadline = (Get-Date).AddSeconds(180)
        $ok = $false
        $lastTick = [DateTime]::MinValue
        while ((Get-Date) -lt $deadline) {
            if (Test-Port 3306) { $ok = $true; break }
            if (((Get-Date) - $lastTick).TotalSeconds -ge 15) { Add-JobLog $job '  ...等待 MySQL'; $lastTick = Get-Date }
            Start-Sleep -Milliseconds 1500
        }
        if (-not $ok) { Fail-Job $job 'MySQL 180s 未就绪'; return }
        Add-JobLog $job 'MySQL 已就绪'

        Set-Stage $job '启动应用' 45
        Add-JobLog $job '启动应用(start.sh)...'
        $code = Invoke-WslBash $job '/apps/project/wxyd/start.sh; sleep 5'
        if ($code -ne 0) { Add-JobLog $job ("[警告] start.sh 退出码 " + $code) }

        Set-Stage $job '等待应用' 60
        Add-JobLog $job '等待应用(8090)就绪...'
        $deadline = (Get-Date).AddSeconds(180)
        $ok = $false
        $lastTick = [DateTime]::MinValue
        while ((Get-Date) -lt $deadline) {
            if (Test-Port 8090) { $ok = $true; break }
            if (((Get-Date) - $lastTick).TotalSeconds -ge 15) { Add-JobLog $job '  ...等待应用'; $lastTick = Get-Date }
            Start-Sleep -Milliseconds 1500
        }
        if (-not $ok) { Fail-Job $job '应用 180s 未就绪，请查看 WSL 内 /apps/project/wxyd/nohup.out'; return }

        Set-JobFields $job @{ state = 'success'; stage = '完成'; progress = 100; endedAt = (Get-Date).ToString('o') }
        Add-JobLog $job '启动完成，打开运维管理台...'
        Set-Navigate 'ops'
    }

    # ---------- 关机任务 ----------
    function Invoke-PowerStop($job) {
        # 先置关机标记：此后状态轮询不再调用 wsl.exe，避免把刚关闭的 WSL 重新唤醒
        [System.Threading.Monitor]::Enter($state.lock)
        try { $state.wslOff = $true } finally { [System.Threading.Monitor]::Exit($state.lock) }
        Set-Stage $job '停止应用' 20
        Add-JobLog $job '停止应用...'
        [void](Invoke-WslBash $job "pkill -f 'app-1.0.0.jar' || true; systemctl stop wxyd-keeper >/dev/null 2>&1 || true")
        Set-Stage $job '关闭 WSL' 60
        Add-JobLog $job '关闭 WSL(含 MySQL/隧道/保活)...'
        & wsl.exe --shutdown 2>&1 | ForEach-Object { Add-JobLog $job ("  " + [string]$_) }
        # 等待发行版真正退出（wsl --shutdown 是异步的；--list --running 不会唤醒 WSL）
        $running = @()
        $deadline = (Get-Date).AddSeconds(20)
        while ((Get-Date) -lt $deadline) {
            Start-Sleep -Milliseconds 800
            $running = @()
            try {
                $running = @(& wsl.exe --list --running --quiet 2>$null | ForEach-Object {
                    $s = ([string]$_).Replace("`0", '').Trim()
                    if ($s) { $s }
                })
            } catch { }
            if ($running.Count -eq 0) { break }
        }
        # 兜底清理残留的 wsl.exe 进程（保活/会话），确保 WSL 完全停止
        try {
            $left = @(Get-Process -Name 'wsl' -ErrorAction SilentlyContinue)
            if ($left.Count -gt 0) {
                foreach ($p in $left) { try { $p.Kill() } catch { } }
                Add-JobLog $job ("已清理残留 wsl.exe 进程 " + $left.Count + " 个")
            }
        } catch { }
        if ($running.Count -gt 0) {
            Add-JobLog $job ("[警告] 仍有运行中的 WSL 发行版: " + ($running -join ', '))
        } else {
            Add-JobLog $job 'WSL 已停止'
        }
        Add-JobLog $job '已全部关机。'
        Set-JobFields $job @{ state = 'success'; stage = '完成'; progress = 100; endedAt = (Get-Date).ToString('o') }
        Set-Navigate 'offline'
    }

    # ---------- 一键部署流水线 ----------
    function Invoke-Deploy($job) {
        $root = 'D:\GIT\wxyd'
        $ts = Get-Date -Format 'yyyyMMddHHmmss'
        $backupName = "app-1.0.0-$ts.jar"

        # [1/5 构建]
        Set-Stage $job '构建' 5
        Add-JobLog $job '[1/5 构建] mvn -pl app clean package -DskipTests'
        $exit = Invoke-Maven $job $root
        if ($exit -ne 0) { Fail-Job $job ("构建失败，退出码 " + $exit); return }
        Add-JobLog $job '[1/5 构建] 成功'

        # [2/5 备份]
        Set-Stage $job '备份' 25
        Add-JobLog $job ("[2/5 备份] 备份旧 jar 为 releases/" + $backupName)
        $bash = 'set -e; mkdir -p /apps/project/wxyd/releases; if [ -f /apps/project/wxyd/app-1.0.0.jar ]; then cp /apps/project/wxyd/app-1.0.0.jar /apps/project/wxyd/releases/' + $backupName + '; echo "已备份: ' + $backupName + '"; else echo "旧 jar 不存在，跳过备份"; fi; ls -1t /apps/project/wxyd/releases/app-1.0.0-*.jar 2>/dev/null | tail -n +6 | xargs -r rm -f; echo "备份清理完成(保留最近5份)"'
        $exit = Invoke-WslBash $job $bash
        if ($exit -ne 0) { Fail-Job $job ("备份失败，退出码 " + $exit); return }

        # [3/5 拷贝]
        Set-Stage $job '拷贝' 40
        Add-JobLog $job '[3/5 拷贝] 拷贝新 jar 到 WSL /apps/project/wxyd/app-1.0.0.jar'
        $bash = 'set -e; if [ ! -f /mnt/d/GIT/wxyd/app/target/app-1.0.0.jar ]; then echo "构建产物不存在: /mnt/d/GIT/wxyd/app/target/app-1.0.0.jar"; exit 1; fi; cp /mnt/d/GIT/wxyd/app/target/app-1.0.0.jar /apps/project/wxyd/app-1.0.0.jar; ls -l /apps/project/wxyd/app-1.0.0.jar'
        $exit = Invoke-WslBash $job $bash
        if ($exit -ne 0) { Fail-Job $job ("拷贝失败，退出码 " + $exit); return }

        # [4/5 重启]
        Set-Stage $job '重启' 55
        Add-JobLog $job '[4/5 重启] 执行 start.sh'
        $exit = Invoke-WslBash $job '/apps/project/wxyd/start.sh; sleep 5'
        if ($exit -ne 0) { Add-JobLog $job ("[警告] start.sh 退出码 " + $exit) }

        # [5/5 校验]
        Set-Stage $job '校验' 65
        Add-JobLog $job '[5/5 校验] 等待健康检查 /api/actuator/health (≤90s)'
        $ok = Wait-Health $job 90 65 95
        if ($ok) {
            Add-JobLog $job '[5/5 校验] 健康检查通过，发布成功'
            Set-JobFields $job @{ state = 'success'; stage = '完成'; progress = 100; endedAt = (Get-Date).ToString('o') }
            return
        }

        # 校验失败 -> 自动回滚上一版
        Add-JobLog $job '[5/5 校验] 健康检查失败，自动回滚上一版本...'
        Set-Stage $job '自动回滚' 75
        $rbOk = Invoke-RollbackCore $job ''
        if ($rbOk) {
            Add-JobLog $job '[回滚] 已回滚到上一版本，健康检查通过'
        } else {
            Add-JobLog $job '[回滚] 回滚后健康检查未通过，请手动排查'
        }
        Set-JobFields $job @{ state = 'rolled_back'; stage = '已回滚'; progress = 100; endedAt = (Get-Date).ToString('o') }
    }

    # ---------- 手动回滚任务 ----------
    function Invoke-Rollback($job, [string]$fileName) {
        Set-Stage $job '回滚' 10
        Add-JobLog $job '[回滚] 开始回滚...'
        $ok = Invoke-RollbackCore $job $fileName
        if ($ok) {
            Add-JobLog $job '[回滚] 回滚成功，健康检查通过'
            Set-JobFields $job @{ state = 'success'; stage = '完成'; progress = 100; endedAt = (Get-Date).ToString('o') }
        } else {
            Add-JobLog $job '[回滚] 回滚失败'
            Set-JobFields $job @{ state = 'failed'; endedAt = (Get-Date).ToString('o') }
        }
    }

    # ---------- Worker 主循环：单任务串行 ----------
    while (-not $state.stop) {
        $spec = $null
        [System.Threading.Monitor]::Enter($state.lock)
        try {
            if ($null -ne $state.pendingJob) {
                $spec = $state.pendingJob
                $state.pendingJob = $null
            }
        } finally {
            [System.Threading.Monitor]::Exit($state.lock)
        }
        if ($null -eq $spec) {
            [void]$state.queueEvent.WaitOne(300)
            continue
        }
        $job = $state.jobs[$spec.jobId]
        try {
            switch ($spec.type) {
                'power_start' { Invoke-PowerStart $job }
                'power_stop'  { Invoke-PowerStop $job }
                'deploy'      { Invoke-Deploy $job }
                'rollback'    { Invoke-Rollback $job $spec.file }
            }
        } catch {
            Add-JobLog $job ("[异常] " + $_.Exception.Message)
            Set-JobFields $job @{ state = 'failed'; endedAt = (Get-Date).ToString('o') }
        } finally {
            [System.Threading.Monitor]::Enter($state.lock)
            try { $state.busy = $false } finally { [System.Threading.Monitor]::Exit($state.lock) }
        }
    }
}

# ---------- 本地控制通道脚本（HttpListener Runspace，仅 127.0.0.1:18090） ----------
$serverScript = {
    param($listener, $state, $offlineHtml)

    try { [Console]::OutputEncoding = [System.Text.Encoding]::UTF8 } catch { }

    function Get-AllowedOrigin([string]$origin) {
        $allowed = @('http://localhost:8090', 'http://127.0.0.1:8090', 'null')
        if ($origin -and ($allowed -contains $origin)) { return $origin }
        return $null
    }

    function Add-CorsHeaders($ctx) {
        $origin = $ctx.Request.Headers['Origin']
        $allow = Get-AllowedOrigin $origin
        if ($allow) {
            $ctx.Response.Headers.Add('Access-Control-Allow-Origin', $allow)
        } elseif ([string]::IsNullOrEmpty($origin)) {
            # 无 Origin（同源/本机直接请求）给默认值，便于调试
            $ctx.Response.Headers.Add('Access-Control-Allow-Origin', 'http://localhost:8090')
        }
        $ctx.Response.Headers.Add('Vary', 'Origin')
        $ctx.Response.Headers.Add('Access-Control-Allow-Methods', 'GET, POST, OPTIONS')
        $ctx.Response.Headers.Add('Access-Control-Allow-Headers', 'Content-Type')
    }

    function Send-Json($ctx, [int]$code, $obj) {
        $json = ''
        if ($null -ne $obj) { $json = $obj | ConvertTo-Json -Depth 6 -Compress }
        $bytes = [System.Text.Encoding]::UTF8.GetBytes($json)
        try {
            $ctx.Response.StatusCode = $code
            $ctx.Response.ContentType = 'application/json; charset=utf-8'
            $ctx.Response.ContentLength64 = $bytes.Length
            Add-CorsHeaders $ctx
            if ($bytes.Length -gt 0) { $ctx.Response.OutputStream.Write($bytes, 0, $bytes.Length) }
            $ctx.Response.Close()
        } catch { }
    }

    function Send-Html($ctx, [int]$code, [string]$html) {
        $bytes = [System.Text.Encoding]::UTF8.GetBytes($html)
        try {
            $ctx.Response.StatusCode = $code
            $ctx.Response.ContentType = 'text/html; charset=utf-8'
            $ctx.Response.ContentLength64 = $bytes.Length
            $ctx.Response.OutputStream.Write($bytes, 0, $bytes.Length)
            $ctx.Response.Close()
        } catch { }
    }

    function Send-Empty($ctx, [int]$code) {
        try {
            $ctx.Response.StatusCode = $code
            $ctx.Response.ContentLength64 = 0
            Add-CorsHeaders $ctx
            $ctx.Response.Close()
        } catch { }
    }

    function Test-TcpPort([int]$port) {
        try {
            $c = New-Object System.Net.Sockets.TcpClient
            $r = $c.BeginConnect('127.0.0.1', $port, $null, $null)
            $ok = $r.AsyncWaitHandle.WaitOne(1200, $false)
            if ($ok) { try { $c.EndConnect($r) } catch { $ok = $false } }
            $c.Close()
            return $ok
        } catch { return $false }
    }

    # 公网健康检查，结果缓存 30s
    function Get-PublicUp {
        $now = Get-Date
        [System.Threading.Monitor]::Enter($state.lock)
        try {
            if (($now - $state.pubAt).TotalSeconds -lt 30) {
                return [bool]$state.pubUp
            }
        } finally {
            [System.Threading.Monitor]::Exit($state.lock)
        }
        $up = $false
        try {
            $req = [System.Net.HttpWebRequest]::Create('https://wxyd.us.ci/api/actuator/health')
            $req.UserAgent = 'Mozilla/5.0 (compatible; XiaozeOpsHealth/1.0)'
            $req.Timeout = 4000
            $req.ReadWriteTimeout = 4000
            $req.AllowAutoRedirect = $false
            $resp = $req.GetResponse()
            $up = ([int]$resp.StatusCode -eq 200)
            $resp.Close()
        } catch { $up = $false }
        [System.Threading.Monitor]::Enter($state.lock)
        try {
            $state.pubUp = $up
            $state.pubAt = Get-Date
        } finally {
            [System.Threading.Monitor]::Exit($state.lock)
        }
        return $up
    }

    # WSL 保活进程检测（base64 传脚本，避免 pgrep 匹配到自身命令行）
    # 先看 Ubuntu 是否在运行，避免关机后轮询状态又把 WSL 唤醒
    function Get-WslRunning {
        try {
            $out = & wsl.exe --list --running --quiet 2>$null
            $names = @()
            foreach ($ln in @($out)) {
                $s = ([string]$ln).Replace("`0", '').Trim()
                if ($s) { $names += $s }
            }
            return $names
        } catch { return @() }
    }

    function Get-KeeperUp {
        try {
            # 已关机状态：直接返回 false，不执行任何 wsl 命令（否则 wsl -d Ubuntu 会把 WSL 唤醒）
            if ($state.wslOff) { return $false }
            $running = @(Get-WslRunning)
            if ($running -notcontains 'Ubuntu') { return $false }
            $bash = 'pgrep -f "sleep infinity" >/dev/null 2>&1'
            $b64 = [Convert]::ToBase64String([System.Text.Encoding]::UTF8.GetBytes($bash))
            $out = & wsl.exe -d Ubuntu -e bash -c "echo $b64 | base64 -d | bash" 2>$null
            return ($LASTEXITCODE -eq 0)
        } catch { return $false }
    }

    function Get-JobSnapshot($job) {
        [System.Threading.Monitor]::Enter($state.lock)
        try {
            return @{
                jobId     = [string]$job['jobId']
                type      = [string]$job['type']
                state     = [string]$job['state']
                stage     = [string]$job['stage']
                progress  = [int]$job['progress']
                log       = [string]$job['log']
                startedAt = [string]$job['startedAt']
                endedAt   = [string]$job['endedAt']
            }
        } finally {
            [System.Threading.Monitor]::Exit($state.lock)
        }
    }

    # 创建任务并入队；已有任务运行返回 $null
    function Start-NewJob([string]$type, [string]$jobType, $extra) {
        [System.Threading.Monitor]::Enter($state.lock)
        try {
            if ($state.busy) { return $null }
            $state.busy = $true
            $jobId = [Guid]::NewGuid().ToString('N').Substring(0, 12)
            $lines = New-Object System.Collections.ArrayList
            $job = [hashtable]::Synchronized(@{
                jobId     = $jobId
                type      = $jobType
                state     = 'running'
                stage     = '排队'
                progress  = 0
                log       = ''
                startedAt = (Get-Date).ToString('o')
                endedAt   = ''
                _lines    = $lines
            })
            $state.jobs[$jobId] = $job
            $spec = @{ jobId = $jobId; type = $type }
            if ($null -ne $extra) {
                foreach ($k in $extra.Keys) { $spec[$k] = $extra[$k] }
            }
            $state.pendingJob = $spec
            [void]$state.queueEvent.Set()
            return $jobId
        } finally {
            [System.Threading.Monitor]::Exit($state.lock)
        }
    }

    function Invoke-WslRaw([string]$bash) {
        $b64 = [Convert]::ToBase64String([System.Text.Encoding]::UTF8.GetBytes($bash))
        $out = & wsl.exe -d Ubuntu -e bash -c "echo $b64 | base64 -d | bash" 2>$null
        return @($out)
    }

    while ($true) {
        $ctx = $null
        try {
            $ctx = $listener.GetContext()
        } catch {
            break
        }
        try {
            $req = $ctx.Request
            $method = $req.HttpMethod.ToUpper()
            $path = $req.Url.AbsolutePath

            if ($method -eq 'OPTIONS') {
                Send-Empty $ctx 204
            }
            elseif ($path -eq '/shell/ping' -and $method -eq 'GET') {
                # 轻量存活探测：不查 WSL/公网，立即返回，供页面判断壳通道是否可用
                Send-Json $ctx 200 @{ ok = $true }
            }
            elseif ($path -eq '/shell/status' -and $method -eq 'GET') {
                $appUp = Test-TcpPort 8090
                $mysqlUp = Test-TcpPort 3306
                $pubUp = Get-PublicUp
                $keeperUp = Get-KeeperUp
                Send-Json $ctx 200 @{ appUp = $appUp; mysqlUp = $mysqlUp; pubUp = $pubUp; keeperUp = $keeperUp }
            }
            elseif ($path -eq '/shell/power/start' -and $method -eq 'POST') {
                $id = Start-NewJob 'power_start' 'power' $null
                if ($null -eq $id) { Send-Json $ctx 409 @{ error = '任务进行中' } }
                else { Send-Json $ctx 200 @{ accepted = $true; jobId = $id } }
            }
            elseif ($path -eq '/shell/power/stop' -and $method -eq 'POST') {
                $id = Start-NewJob 'power_stop' 'power' $null
                if ($null -eq $id) { Send-Json $ctx 409 @{ error = '任务进行中' } }
                else { Send-Json $ctx 200 @{ accepted = $true; jobId = $id } }
            }
            elseif ($path -eq '/shell/deploy' -and $method -eq 'POST') {
                $id = Start-NewJob 'deploy' 'deploy' $null
                if ($null -eq $id) { Send-Json $ctx 409 @{ error = '任务进行中' } }
                else { Send-Json $ctx 200 @{ accepted = $true; jobId = $id } }
            }
            elseif ($path -eq '/shell/deploy/rollback' -and $method -eq 'POST') {
                $body = ''
                try {
                    $sr = New-Object System.IO.StreamReader($req.InputStream, [System.Text.Encoding]::UTF8)
                    $body = $sr.ReadToEnd()
                    $sr.Close()
                } catch { }
                $file = ''
                if (-not [string]::IsNullOrWhiteSpace($body)) {
                    try {
                        $j = $body | ConvertFrom-Json
                        if ($null -ne $j -and $null -ne $j.file) { $file = [string]$j.file }
                    } catch { }
                }
                $file = $file.Trim()
                if ($file -and (($file -match '[\\/]') -or ($file -match '\.\.') -or ($file -notmatch '^[A-Za-z0-9][A-Za-z0-9._-]*\.jar$'))) {
                    Send-Json $ctx 400 @{ error = '非法文件名' }
                } else {
                    $id = Start-NewJob 'rollback' 'deploy' @{ file = $file }
                    if ($null -eq $id) { Send-Json $ctx 409 @{ error = '任务进行中' } }
                    else { Send-Json $ctx 200 @{ accepted = $true; jobId = $id } }
                }
            }
            elseif ($path -eq '/shell/job/status' -and $method -eq 'GET') {
                $jobId = [string]$req.QueryString['jobId']
                if ([string]::IsNullOrWhiteSpace($jobId)) {
                    Send-Json $ctx 400 @{ error = '缺少 jobId' }
                } else {
                    $job = $state.jobs[$jobId]
                    if ($null -eq $job) { Send-Json $ctx 404 @{ error = '任务不存在' } }
                    else { Send-Json $ctx 200 (Get-JobSnapshot $job) }
                }
            }
            elseif ($path -eq '/shell/deploy/history' -and $method -eq 'GET') {
                $releases = @()
                $bash = 'cd /apps/project/wxyd/releases 2>/dev/null && for f in *.jar; do [ -e "$f" ] || continue; printf "%s|%s|%s\n" "$f" "$(stat -c %s "$f")" "$(stat -c %y "$f")"; done'
                $lines = Invoke-WslRaw $bash
                foreach ($ln in $lines) {
                    $s = ([string]$ln).Trim()
                    if (-not $s) { continue }
                    $parts = $s.Split('|')
                    if ($parts.Length -ge 3) {
                        $sz = [int64]0
                        [void][int64]::TryParse($parts[1], [ref]$sz)
                        $releases += @{ file = $parts[0]; size = $sz; time = $parts[2] }
                    }
                }
                if ($releases.Count -gt 1) {
                    $releases = @($releases | Sort-Object -Property @{ Expression = { $_.time }; Descending = $true })
                }

                $cur = @{ file = 'app-1.0.0.jar'; size = [int64]0; time = ''; gitRev = '' }
                $bash2 = 'f=/apps/project/wxyd/app-1.0.0.jar; if [ -f "$f" ]; then printf "%s|%s\n" "$(stat -c %s "$f")" "$(stat -c %y "$f")"; fi'
                $curLines = Invoke-WslRaw $bash2
                foreach ($ln in $curLines) {
                    $s = ([string]$ln).Trim()
                    if (-not $s) { continue }
                    $parts = $s.Split('|')
                    if ($parts.Length -ge 2) {
                        $sz = [int64]0
                        [void][int64]::TryParse($parts[0], [ref]$sz)
                        $cur.size = $sz
                        $cur.time = $parts[1]
                    }
                }
                try {
                    $g = & git -C 'D:\GIT\wxyd' rev-parse --short HEAD 2>$null
                    if ($LASTEXITCODE -eq 0 -and $g) {
                        $cur.gitRev = ([string]($g | Select-Object -First 1)).Trim()
                    }
                } catch { }
                Send-Json $ctx 200 @{ releases = @($releases); current = $cur }
            }
            elseif ($path -eq '/offline' -and $method -eq 'GET') {
                Send-Html $ctx 200 $offlineHtml
            }
            else {
                Send-Json $ctx 404 @{ error = '未找到' }
            }
        } catch {
            try { Send-Json $ctx 500 @{ error = $_.Exception.Message } } catch { }
        }
    }
}

# ---------- 启动本地控制通道 ----------
$listener = $null
try {
    $listener = New-Object System.Net.HttpListener
    $listener.Prefixes.Add('http://127.0.0.1:18090/')
    $listener.Start()
    $script:listenerOk = $true
} catch {
    $script:listenerOk = $false
    $script:listenerError = $_.Exception.Message
}

$script:workerPs = $null
$script:workerRs = $null
$script:serverWorkers = @()
if ($script:listenerOk) {
    # 启动 Job Worker Runspace
    try {
        $wrs = [runspacefactory]::CreateRunspace()
        $wrs.Open()
        $wps = [powershell]::Create()
        $wps.Runspace = $wrs
        [void]$wps.AddScript($workerScript.ToString()).AddArgument($state)
        [void]$wps.BeginInvoke()
        $script:workerPs = $wps
        $script:workerRs = $wrs
    } catch { }

    # 启动 2 个 HttpListener 处理 Runspace（并发处理请求，避免 WSL 检测阻塞 job 轮询）
    for ($i = 0; $i -lt 2; $i++) {
        try {
            $srs = [runspacefactory]::CreateRunspace()
            $srs.Open()
            $sps = [powershell]::Create()
            $sps.Runspace = $srs
            [void]$sps.AddScript($serverScript.ToString()).AddArgument($listener).AddArgument($state).AddArgument($offlineHtml)
            [void]$sps.BeginInvoke()
            $script:serverWorkers += @{ ps = $sps; rs = $srs }
        } catch { }
    }
}

# ---------- 加载 WebView2 SDK（scripts/lib） ----------
$libDir = Join-Path $PSScriptRoot 'lib'
try {
    $coreDll = Join-Path $libDir 'Microsoft.Web.WebView2.Core.dll'
    $wfDll = Join-Path $libDir 'Microsoft.Web.WebView2.WinForms.dll'
    $loaderDll = Join-Path $libDir 'WebView2Loader.dll'
    if (-not ((Test-Path $coreDll) -and (Test-Path $wfDll) -and (Test-Path $loaderDll))) {
        throw "WebView2 SDK DLL 缺失: $libDir"
    }
    Add-Type -Path $coreDll
    Add-Type -Path $wfDll
    $script:webView2Ok = $true
} catch {
    $script:webView2Ok = $false
    $script:webView2Error = $_.Exception.Message
}

function Test-PortMain([int]$port) {
    try {
        $c = New-Object System.Net.Sockets.TcpClient
        $r = $c.BeginConnect('127.0.0.1', $port, $null, $null)
        $ok = $r.AsyncWaitHandle.WaitOne(1200, $false)
        $c.Close()
        return $ok
    } catch { return $false }
}

# 启动前先探测 8090：UP 进运维台，DOWN 进离线开机页
$script:startAppUp = Test-PortMain 8090

# ---------- 窗体图标：从 ico 文件字节加载（比 ExtractAssociatedIcon 更可靠），任务栏/标题栏/托盘共用 ----------
function Get-XiaozeIcon {
    try {
        $icoPath = Join-Path $PSScriptRoot 'wxyd-niu-art2.ico'
        if (Test-Path $icoPath) {
            $bytes = [System.IO.File]::ReadAllBytes($icoPath)
            $ms = New-Object System.IO.MemoryStream(, $bytes)
            return New-Object System.Drawing.Icon($ms)
        }
    } catch { }
    return $null
}

function Set-AppIcon {
    try {
        $ico = Get-XiaozeIcon
        if ($ico) { $form.Icon = $ico }
    } catch { }
}

# ---------- 窗体 ----------
$form = New-Object System.Windows.Forms.Form
$form.Text = '小泽助手 · 运维管理台'
$form.Size = New-Object System.Drawing.Size(1180, 760)
$form.MinimumSize = New-Object System.Drawing.Size(820, 560)
$form.StartPosition = 'CenterScreen'
$form.FormBorderStyle = 'Sizable'
$form.BackColor = [System.Drawing.Color]::FromArgb(28, 30, 38)
try {
    $ico = Get-XiaozeIcon
    if ($ico) { $form.Icon = $ico }
} catch { }

# 降级提示层（WebView2 初始化失败时显示）
$fallbackLabel = New-Object System.Windows.Forms.Label
$fallbackLabel.Dock = 'Fill'
$fallbackLabel.TextAlign = 'MiddleCenter'
$fallbackLabel.ForeColor = [System.Drawing.Color]::Gainsboro
$fallbackLabel.BackColor = [System.Drawing.Color]::FromArgb(28, 30, 38)
$fallbackLabel.Font = New-Object System.Drawing.Font('Microsoft YaHei UI', 12)
$fallbackLabel.Text = '正在加载运维管理台...'
$fallbackLabel.Visible = $false
$form.Controls.Add($fallbackLabel)

# WebView2 控件填满窗体
$webView = $null
if ($script:webView2Ok) {
    try {
        $webView = New-Object Microsoft.Web.WebView2.WinForms.WebView2
        $webView.Dock = 'Fill'
        $form.Controls.Add($webView)
        $webView.BringToFront()
    } catch {
        $script:webView2Ok = $false
        $script:webView2Error = $_.Exception.Message
        $webView = $null
    }
}

$script:webInitStarted = $false
$script:webInitStage = 0      # 0 未开始 / 1 等待 EnsureCoreWebView2Async / 2 就绪 / 99 失败
$script:webInitStart = [DateTime]::MinValue
$script:webInitTask = $null
$script:webInitError = ''

function Navigate-ToOps {
    if ($webView -and $script:webReady) {
        try { $webView.CoreWebView2.Navigate('http://localhost:8090/api/ops.html') } catch { }
    }
}

function Navigate-ToOffline {
    if ($webView -and $script:webReady) {
        try { $webView.CoreWebView2.Navigate('http://127.0.0.1:18090/offline') } catch { }
    }
}

# 降级：打开系统默认浏览器 + 窗体显示说明（托盘仍可用）
function Fallback-WebView {
    $script:webReady = $false
    if ($webView) { try { $webView.Visible = $false } catch { } }
    $fallbackLabel.Visible = $true

    $script:startAppUp = Test-PortMain 8090
    $url = $null
    $hint = ''
    if ($script:startAppUp) {
        $url = 'http://localhost:8090/api/ops.html'
        $hint = 'WebView2 初始化失败，已用系统默认浏览器打开运维管理台。'
    } elseif ($script:listenerOk) {
        $url = 'http://127.0.0.1:18090/offline'
        $hint = 'WebView2 初始化失败，应用未启动，已用系统默认浏览器打开离线开机页。'
    } else {
        $hint = 'WebView2 初始化失败，应用未启动，且本地控制通道不可用。'
    }
    if ($url) { try { Start-Process $url } catch { } }
    $reason = ''
    if ($script:webView2Error) { $reason = $script:webView2Error }
    if ($script:webInitError) { $reason = $script:webInitError }
    if ($reason) { $hint = $hint + "`r`n原因: " + $reason }
    if ($script:listenerError) { $hint = $hint + "`r`n控制通道: " + $script:listenerError }
    $fallbackLabel.Text = $hint + "`r`n`r`n窗口可最小化到托盘，右键托盘图标可显示主窗口或退出。"
}

function Start-WebViewInit {
    if ($script:webInitStarted) { return }
    $script:webInitStarted = $true
    $script:webInitStart = Get-Date
    try {
        $udf = Join-Path $env:LOCALAPPDATA 'XiaozeHelper\WebView2'
        if (-not (Test-Path $udf)) { New-Item -ItemType Directory -Path $udf -Force | Out-Null }
        $props = New-Object Microsoft.Web.WebView2.WinForms.CoreWebView2CreationProperties
        $props.UserDataFolder = $udf
        $webView.CreationProperties = $props
        $script:webInitTask = $webView.EnsureCoreWebView2Async($null)
        $script:webInitStage = 1
    } catch {
        $script:webInitError = $_.Exception.Message
        $script:webInitStage = 99
    }
}

# WebView2 异步初始化轮询定时器（不阻塞 UI）
$webInitTimer = New-Object System.Windows.Forms.Timer
$webInitTimer.Interval = 150
$webInitTimer.Add_Tick({
    if (-not $script:webView2Ok) { $webInitTimer.Stop(); Fallback-WebView; return }
    if (-not $script:webInitStarted) { Start-WebViewInit; return }
    if ($script:webInitStage -eq 99) { $webInitTimer.Stop(); Fallback-WebView; return }
    if ($script:webInitStage -eq 1) {
        $t = $script:webInitTask
        if ($t -and $t.IsCompleted) {
            if ($t.IsFaulted -or $t.IsCanceled) {
                try { $script:webInitError = $t.Exception.GetBaseException().Message } catch { $script:webInitError = 'WebView2 初始化失败' }
                $script:webInitStage = 99
                $webInitTimer.Stop()
                Fallback-WebView
                return
            }
            $script:webReady = $true
            $script:webInitStage = 2
            $webInitTimer.Stop()
            # WebView2 加载页面后会用站点 favicon 覆盖窗口图标，导航完成时重设一次本应用图标
            try { $webView.CoreWebView2.add_NavigationCompleted({ Set-AppIcon }) } catch { }
            if ($script:startAppUp) {
                Navigate-ToOps
            } elseif ($script:listenerOk) {
                Navigate-ToOffline
            } else {
                Fallback-WebView
            }
        } elseif (((Get-Date) - $script:webInitStart).TotalSeconds -gt 25) {
            $script:webInitError = 'WebView2 初始化超时'
            $script:webInitStage = 99
            $webInitTimer.Stop()
            Fallback-WebView
        }
    }
})

# ---------- 窗口显示/居中/托盘 ----------
function Show-Main {
    $form.Show()
    $form.WindowState = 'Normal'
    $wa = [System.Windows.Forms.Screen]::PrimaryScreen.WorkingArea
    $form.Location = New-Object System.Drawing.Point(
        ($wa.Left + [int](($wa.Width - $form.Width) / 2)),
        ($wa.Top + [int](($wa.Height - $form.Height) / 2)))
    $notifyIcon.Visible = $false
    $form.TopMost = $true
    $form.TopMost = $false
    [void]$form.Activate()
    [void]$form.Focus()
}

function Hide-ToTray {
    $notifyIcon.Visible = $true
    $form.Hide()
}

# 托盘图标（最小化/关闭后缩到托盘）
$notifyIcon = New-Object System.Windows.Forms.NotifyIcon
$notifyIcon.Text = '小泽助手 · 运维管理台'
try { $notifyIcon.Icon = $form.Icon } catch { }
$notifyIcon.Visible = $false
$trayMenu = New-Object System.Windows.Forms.ContextMenu
$miShow = $trayMenu.MenuItems.Add('显示主窗口')
$miExit = $trayMenu.MenuItems.Add('退出')
$notifyIcon.ContextMenu = $trayMenu
$miShow.Add_Click({ Show-Main })
$miExit.Add_Click({
    $script:realExit = $true
    $notifyIcon.Visible = $false
    $form.Close()
})
$notifyIcon.Add_DoubleClick({ Show-Main })

# 最小化或点 × => 缩到托盘；托盘「退出」才真正退出
$form.Add_Resize({
    if ($form.WindowState -eq 'Minimized') { Hide-ToTray }
})
$form.Add_FormClosing({
    param($s, $e)
    if (-not $script:realExit) {
        $e.Cancel = $true
        Hide-ToTray
        return
    }
    # 真正退出：停止定时器、控制通道、后台 Runspace
    try { $uiTimer.Stop() } catch { }
    try { $webInitTimer.Stop() } catch { }
    try {
        [System.Threading.Monitor]::Enter($state.lock)
        try { $state.stop = $true } finally { [System.Threading.Monitor]::Exit($state.lock) }
        [void]$state.queueEvent.Set()
    } catch { }
    try { if ($listener) { $listener.Stop(); $listener.Close() } } catch { }
    try { if ($script:workerPs) { [void]$script:workerPs.BeginStop($null, $null) } } catch { }
    foreach ($srv in $script:serverWorkers) {
        try { [void]$srv.ps.BeginStop($null, $null) } catch { }
    }
    try { if ($webView) { $webView.Dispose() } } catch { }
    $notifyIcon.Visible = $false
    try { $mutex.ReleaseMutex() } catch { }
})

$form.Add_Shown({
    if ($script:webView2Ok -and $webView) {
        $webInitTimer.Start()
    } else {
        Fallback-WebView
    }
})

# ---------- UI 定时器：处理「再次启动弹窗」信号 + 后台任务导航请求 ----------
$uiTimer = New-Object System.Windows.Forms.Timer
$uiTimer.Interval = 200
$uiTimer.Add_Tick({
    if ($showEvent -and $showEvent.WaitOne(0)) { Show-Main }
    $nav = $null
    try {
        [System.Threading.Monitor]::Enter($state.lock)
        try {
            if ($state.navigateTarget) {
                $nav = [string]$state.navigateTarget
                $state.navigateTarget = $null
            }
        } finally { [System.Threading.Monitor]::Exit($state.lock) }
    } catch { }
    if ($nav -and $script:webReady) {
        if ($nav -eq 'ops') { Navigate-ToOps }
        elseif ($nav -eq 'offline') { Navigate-ToOffline }
    }
})
$uiTimer.Start()

[System.Windows.Forms.Application]::Run($form)
