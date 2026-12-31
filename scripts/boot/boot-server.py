#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
应急开机页（不依赖 java 应用）。

背景：隧道（cloudflared token 模式）固定指向 8090，java 应用挂掉后整站不可达，
手机上连开机入口都没有。本脚本在应用挂掉时由 boot-watch.sh 拉起、抢占 8090，
访客打开域名即可看到应急开机页；输入 admin 密码触发 start.sh 开机。
start.sh 会先杀掉占用 8090 的进程（即本页）再启动 java —— 自动完成交接。

开机口令：data/boot-pin.sha256 存放 sha256(hex)。
更换口令：echo -n '新密码' | sha256sum | awk '{print $1}' > data/boot-pin.sha256
测试：BOOT_PORT=8099 python3 boot-server.py
"""
import hashlib
import json
import os
import subprocess
import sys
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

BASE = os.path.dirname(os.path.abspath(__file__))
PIN_FILE = os.path.join(BASE, 'data', 'boot-pin.sha256')
LOG_DIR = os.path.join(BASE, 'data')

# 页面带 BOOTPAGE 标记注释：开机后前端靠"响应里还有没有这个标记"判断应用是否已接管
PAGE = """<!DOCTYPE html>
<!--BOOTPAGE-->
<html lang="zh">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1,user-scalable=no">
<title>小泽助手 · 应急开机</title>
<style>
  :root { color-scheme: dark; }
  * { box-sizing: border-box; margin: 0; padding: 0; }
  body {
    min-height: 100vh; display: flex; align-items: center; justify-content: center;
    background: #0f1420; color: #e8ecf4; font-family: -apple-system, "PingFang SC", "Microsoft YaHei", sans-serif;
    padding: 24px;
  }
  .card {
    width: 100%; max-width: 380px; background: #171e2e; border: 1px solid #2a3550;
    border-radius: 16px; padding: 28px 24px; box-shadow: 0 8px 40px rgba(0,0,0,.45);
  }
  .logo { font-size: 40px; text-align: center; }
  h1 { font-size: 18px; text-align: center; margin: 10px 0 6px; }
  .desc { font-size: 13px; color: #9aa7bf; text-align: center; line-height: 1.6; margin-bottom: 20px; }
  .desc b { color: #ff7a7a; font-weight: 600; }
  input {
    width: 100%; padding: 13px 14px; border-radius: 10px; border: 1px solid #2a3550;
    background: #0f1420; color: #e8ecf4; font-size: 15px; outline: none;
  }
  input:focus { border-color: #4f7cff; }
  button {
    width: 100%; margin-top: 14px; padding: 13px; border: 0; border-radius: 10px;
    background: #4f7cff; color: #fff; font-size: 15px; font-weight: 600; cursor: pointer;
  }
  button:disabled { opacity: .55; }
  .msg { min-height: 18px; font-size: 13px; margin-top: 12px; text-align: center; color: #9aa7bf; }
  .msg.err { color: #ff7a7a; }
  .msg.ok  { color: #5ad19b; }
</style>
</head>
<body>
<div class="card">
  <div class="logo">🔌</div>
  <h1>服务当前已停止</h1>
  <div class="desc">应用进程不在线，这里是<b>应急开机页</b>。<br>输入 admin 密码即可远程开机，约 30 秒后自动进入系统。</div>
  <input type="password" id="pin" placeholder="admin 密码" autocomplete="off">
  <button id="go" type="button">开 机</button>
  <div class="msg" id="msg"></div>
</div>
<script>
  var $ = function (id) { return document.getElementById(id); };
  function setMsg(text, cls) { var m = $('msg'); m.textContent = text || ''; m.className = 'msg' + (cls ? ' ' + cls : ''); }
  $('go').onclick = function () {
    var btn = $('go'), pin = $('pin').value;
    if (!pin) { setMsg('请输入密码', 'err'); return; }
    btn.disabled = true; setMsg('发送开机指令…');
    fetch('/boot', { method: 'POST', headers: {'Content-Type': 'application/json'}, body: JSON.stringify({pin: pin}) })
      .then(function (r) { return r.json().catch(function () { return {}; }); })
      .then(function (res) {
        if (res.ok) {
          setMsg('✅ ' + (res.msg || '开机中') + '，等待应用就绪（约30秒）…', 'ok');
          $('pin').value = '';
          poll();
        } else {
          setMsg(res.msg || '开机失败，请稍后重试', 'err');
          btn.disabled = false;
        }
      })
      .catch(function () { setMsg('网络异常，请重试', 'err'); btn.disabled = false; });
  };
  // 轮询根路径：应急页带有 BOOTPAGE 标记，标记消失说明 java 已接管 8090
  function poll() {
    fetch('/', { cache: 'no-store' })
      .then(function (r) { return r.text(); })
      .then(function (t) {
        if (t.indexOf('BOOTPAGE') < 0) { location.reload(); return; }
        setMsg('⏳ 应用启动中，请稍候…', 'ok');
        setTimeout(poll, 3000);
      })
      .catch(function () { setTimeout(poll, 3000); });
  }
  $('pin').addEventListener('keydown', function (e) { if (e.key === 'Enter') $('go').click(); });
</script>
</body>
</html>
"""


def pin_ok(pin):
    try:
        with open(PIN_FILE, 'r') as f:
            expect = f.read().strip().split()[0].lower()
    except Exception:
        return False
    if not pin:
        return False
    return hashlib.sha256(pin.encode('utf-8')).hexdigest() == expect


class Handler(BaseHTTPRequestHandler):

    def _send(self, code, ctype, body):
        data = body.encode('utf-8') if isinstance(body, str) else body
        self.send_response(code)
        self.send_header('Content-Type', ctype)
        self.send_header('Content-Length', str(len(data)))
        self.send_header('Cache-Control', 'no-store')
        self.end_headers()
        try:
            self.wfile.write(data)
        except Exception:
            pass

    def do_GET(self):
        if self.path in ('/', '/index.html'):
            self._send(200, 'text/html; charset=utf-8', PAGE)
        elif self.path == '/boot-status':
            self._send(200, 'application/json',
                       json.dumps({'mode': 'bootpage', 'app': 'down'}))
        else:
            self._send(404, 'text/plain; charset=utf-8', 'not found')

    def do_POST(self):
        if self.path != '/boot':
            return self._send(404, 'text/plain; charset=utf-8', 'not found')
        try:
            n = int(self.headers.get('Content-Length') or 0)
            req = json.loads(self.rfile.read(n).decode('utf-8') or '{}')
        except Exception:
            return self._send(400, 'application/json',
                              '{"ok":false,"msg":"请求格式错误"}')
        pin = str(req.get('pin') or '')
        if not pin_ok(pin):
            return self._send(403, 'application/json',
                              '{"ok":false,"msg":"密码不正确"}')
        # 开机流程已在跑（boot-run.sh 存活 或 java 进程已在）→ 不重复触发
        r = subprocess.run(['pgrep', '-f', 'boot-run.sh|java .*app-1.0.0.jar'],
                           capture_output=True, text=True)
        if r.returncode == 0:
            return self._send(200, 'application/json',
                              '{"ok":true,"msg":"开机已在进行中"}')
        os.makedirs(LOG_DIR, exist_ok=True)
        logf = open(os.path.join(LOG_DIR, 'boot-run.log'), 'ab')
        subprocess.Popen(['setsid', 'bash', os.path.join(BASE, 'boot-run.sh')],
                         stdout=logf, stderr=subprocess.STDOUT,
                         stdin=subprocess.DEVNULL, start_new_session=True)
        self._send(200, 'application/json',
                   '{"ok":true,"msg":"开机指令已发出"}')

    def log_message(self, fmt, *args):
        sys.stderr.write('%s %s\n' % (self.address_string(), fmt % args))


if __name__ == '__main__':
    port = int(os.environ.get('BOOT_PORT') or 8090)
    ThreadingHTTPServer(('0.0.0.0', port), Handler).serve_forever()
