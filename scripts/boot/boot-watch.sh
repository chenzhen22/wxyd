#!/bin/bash
# 应急开机页看门狗：应用不在（无 java 进程）且 8090 空闲时，拉起应急开机页。
# java 启动后 start.sh 会杀掉 8090 占用者，本循环检测到 java 进程即不再拉起。
while true; do
    if ! pgrep -f 'java .*app-1.0.0.jar' >/dev/null 2>&1 \
       && [ -z "$(lsof -ti:8090 2>/dev/null)" ]; then
        nohup python3 /apps/project/wxyd/boot-server.py \
            >> /apps/project/wxyd/data/boot-server.log 2>&1 &
    fi
    sleep 5
done
