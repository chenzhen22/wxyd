#!/bin/bash
# 应急开机页冒烟测试（不影响正在运行的应用；不发真实开机指令）
HOST="${1:-http://127.0.0.1:8090}"
echo -n "boot_page(含BOOTPAGE标记)="
curl -s --max-time 5 "$HOST/" | grep -c BOOTPAGE
echo -n "boot_status="
curl -s --max-time 5 "$HOST/boot-status"; echo
echo -n "wrong_pin(期望403)="
curl -s --max-time 5 -o /tmp/boot-test-resp.txt -w "%{http_code}" \
    -X POST -H "Content-Type: application/json" -d '{"pin":"definitely-wrong"}' \
    "$HOST/boot"; echo " resp=$(cat /tmp/boot-test-resp.txt)"
