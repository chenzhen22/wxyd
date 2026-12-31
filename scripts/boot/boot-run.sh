#!/bin/bash
# 应急开机执行器：等 MySQL 就绪（最多 90s）→ 调 start.sh 启动应用
# 由 boot-server.py 以 setsid 分离会话拉起；start.sh 会杀掉 8090 上的应急页完成交接
BASE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
echo "===== $(date '+%F %T') 应急开机触发 ====="
for i in $(seq 1 90); do
    (</dev/tcp/127.0.0.1/3306) 2>/dev/null && break
    sleep 1
done
exec bash "${BASE}/start.sh"
