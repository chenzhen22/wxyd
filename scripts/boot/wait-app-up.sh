#!/bin/bash
# 等待应用就绪（404=应急页占位、000=连接失败；非二者即应用上线）
for i in $(seq 1 50); do
    sleep 2
    code=$(curl -s -o /dev/null -w "%{http_code}" --max-time 3 http://127.0.0.1:8090/api/ops/ping)
    if [ "$code" != "000" ] && [ "$code" != "404" ]; then
        echo "APP_UP health=$code after=$((i*2))s"
        exit 0
    fi
done
echo "TIMEOUT"
exit 1
