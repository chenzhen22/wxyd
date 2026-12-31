# wxyd WSL 保活（防闲置回收）
# 原理：WSL 在最后一个客户端会话退出约 60 秒后回收整个 VM（后台 systemd 服务不算活动）。
# 本脚本每 5 秒检查一次 vmmem 进程：VM 活着 → 挂一个 30 秒的会话占住客户端位（防闲置）；
# VM 已死（用户点了关机）→ 不做任何 wsl 调用，绝不把刚关掉的 WSL 唤醒。
while ($true) {
    try {
        $vm = Get-Process -Name vmmem, vmmemWSL -ErrorAction SilentlyContinue
        if ($vm) {
            Start-Process -WindowStyle Hidden -FilePath "wsl.exe" `
                -ArgumentList '-d', 'Ubuntu', '-e', 'bash', '-c', 'sleep 30' `
                -ErrorAction SilentlyContinue
        }
    } catch { }
    Start-Sleep -Seconds 5
}
