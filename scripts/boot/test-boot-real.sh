#!/bin/bash
# 真实开机测试：正确密码触发 /boot → start.sh → 轮询应用健康（生产链路）
HOST="${1:-http://127.0.0.1:8090}"
PIN="${2:?usage: test-boot-real.sh HOST PIN}"
echo "[1] 发送开机指令…"
curl -s --max-time 5 -X POST -H "Content-Type: application/json" \
    -d "{\"pin\":\"$PIN\"}" "$HOST/boot"; echo
echo "[2] 轮询应用健康（最多 100 秒）…"
for i in $(seq 1 50); do
    sleep 2
    code=$(curl -s -o /dev/null -w "%{http_code}" --max-time 3 "$HOST/api/ops/ping" 2>/dev/null)
    # 000=连接失败 404=应急开机页占位（它对未知路径返回404）；java 上线后是 200/302/401
    if [ "$code" != "000" ] && [ "$code" != "404" ]; then
        echo "APP_UP health=$code after=$((i*2))s"
        exit 0
    fi
done
echo "TIMEOUT_APP_NOT_UP"
exit 1
