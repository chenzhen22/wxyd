#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""运维台终端 WS 最终验证：echo + rz shim 引导"""
import socket
import base64
import os
import struct
import json
import time
import re
import urllib.request
import http.cookiejar

BASE = "http://127.0.0.1:8090/api"

cj = http.cookiejar.CookieJar()
opener = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(cj))
body = json.dumps({"body": {"username": "admin", "password": "Admin@2026"}}).encode()
resp = json.loads(opener.open(urllib.request.Request(BASE + "/login", data=body,
        headers={"Content-Type": "application/json"}), timeout=10).read().decode())
assert resp["errorCode"] == "000000", resp
TOKEN = json.loads(opener.open(BASE + "/ops/terminal-token", timeout=10).read().decode())["body"]["token"]
print("token ok:", TOKEN[:8])

key = base64.b64encode(os.urandom(16)).decode()
hs = (f"GET /api/terminal-ws?token={TOKEN} HTTP/1.1\r\nHost: 127.0.0.1:8090\r\n"
      "Upgrade: websocket\r\nConnection: Upgrade\r\n"
      f"Sec-WebSocket-Key: {key}\r\nSec-WebSocket-Version: 13\r\n\r\n")
s = socket.create_connection(("127.0.0.1", 8090), timeout=10)
s.sendall(hs.encode())
data = b""
while b"\r\n\r\n" not in data:
    data += s.recv(4096)
assert "101" in data.split(b"\r\n\r\n")[0].decode(errors="replace"), data[:200]
print("ws 101 ok")


def send_text(p):
    d = p.encode("utf-8")
    mask = os.urandom(4)
    h = bytes([0x81])
    n = len(d)
    if n < 126:
        h += bytes([0x80 | n])
    else:
        h += bytes([0x80 | 126]) + struct.pack(">H", n)
    s.sendall(h + mask + bytes(b ^ mask[i % 4] for i, b in enumerate(d)))


s.settimeout(2.0)
buf = b""
chunks = []


def recv_frames(sec):
    global buf
    end = time.time() + sec
    while time.time() < end:
        try:
            c = s.recv(65536)
            if not c:
                break
            buf += c
        except socket.timeout:
            break
    while len(buf) >= 2:
        op = buf[0] & 0x0F
        ln = buf[1] & 0x7F
        off = 2
        if ln == 126:
            ln = struct.unpack(">H", buf[2:4])[0]
            off = 4
        if len(buf) < off + ln:
            return
        if op in (1, 2):
            chunks.append(buf[off:off + ln].decode("utf-8", errors="replace"))
        buf = buf[off + ln:]


recv_frames(3)          # 欢迎 + 提示符
send_text("echo ws-shell-ok\r")
recv_frames(2)
send_text("rz\r")
recv_frames(3)
out = "".join(chunks)
clean = re.sub(r"\x1b\[[0-9;?]*[A-Za-z]|\x1b\][^\x07]*\x07", "", out)
print("prompt('#'):", "#" in clean)
print("echo output:", "ws-shell-ok" in clean)
print("rz shim guidance:", "web终端" in clean and "上传" in clean)
print("no bash option error:", "invalid option" not in clean)
idx = clean.find("rz")
print("--- excerpt ---")
print(clean[max(0, idx - 60):idx + 200].replace("\r", "\n") if idx >= 0 else "(none)")
s.close()
