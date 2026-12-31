#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""WSL 交互式终端的 PTY 转发器（运维台终端用）。

由 Java 进程拉起：stdin/stdout 通过管道与 Java 侧 WebSocket 桥接，
内部用 pty.fork() 创建带伪终端的交互式 bash（支持 vim/top 等全屏程序）。
初始窗口大小由环境变量 PTY_ROWS / PTY_COLS 传入；
Java 通过 "\x00RES:rows,cols\n" 前缀消息转发前端 xterm 的实时 resize。
"""
import os
import sys
import pty
import fcntl
import struct
import termios
import select
import threading

ROWS = int(os.environ.get('PTY_ROWS', '30'))
COLS = int(os.environ.get('PTY_COLS', '120'))
SHELL = os.environ.get('PTY_SHELL', 'bash')

pid, fd = pty.fork()
if pid == 0:
    # 子进程：在伪终端里启动交互式 bash
    os.environ['TERM'] = 'xterm-256color'
    os.environ['LANG'] = 'C.UTF-8'
    # shim 目录优先（web 终端把 rz/sz 指向页面上传/下载按钮的提示脚本）
    shims = os.environ.get('PTY_SHIMS', '')
    if shims:
        os.environ['PATH'] = shims + ':' + os.environ.get('PATH', '')
    try:
        os.execvp(SHELL, [SHELL, '-i'])
    except Exception:
        os._exit(1)

# 设置伪终端窗口大小（vim/top 等全屏程序依赖）
fcntl.ioctl(fd, termios.TIOCSWINSZ, struct.pack('HHHH', ROWS, COLS, 0, 0))


def wait_child():
    """shell 退出后结束转发器（Java 侧读到 EOF 即关闭 WebSocket）"""
    try:
        os.waitpid(pid, 0)
    except Exception:
        pass
    try:
        sys.stdout.buffer.flush()
    except Exception:
        pass
    os._exit(0)


threading.Thread(target=wait_child, daemon=True).start()

RESIZE_PREFIX = b'\x00RES:'

while True:
    try:
        r, _, _ = select.select([fd, sys.stdin], [], [], 0.5)
    except Exception:
        break
    if fd in r:
        try:
            data = os.read(fd, 65536)
        except OSError:
            break
        if not data:
            break
        try:
            sys.stdout.buffer.write(data)
            sys.stdout.buffer.flush()
        except Exception:
            break
    if sys.stdin in r:
        try:
            data = sys.stdin.buffer.read1(65536)
        except Exception:
            break
        if not data:
            break
        if data.startswith(RESIZE_PREFIX):
            rest = b''
            try:
                end = data.index(b'\n')
                rows, cols = data[5:end].decode('utf-8').strip().split(',')
                fcntl.ioctl(fd, termios.TIOCSWINSZ,
                            struct.pack('HHHH', int(rows), int(cols), 0, 0))
                rest = data[end + 1:]
            except Exception:
                rest = b''
            if rest:
                try:
                    os.write(fd, rest)
                except Exception:
                    break
        else:
            try:
                os.write(fd, data)
            except Exception:
                break
