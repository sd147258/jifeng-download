# -*- coding: utf-8 -*-
"""全局限速的 Range 服务器：所有连接共享一个带宽桶，模拟真实宽带被下载占满的情形。"""
import os, re, socket, threading, time

PORT = 8796
FILE = os.path.join(os.path.dirname(os.path.abspath(__file__)), "long_fast.mp4")
RATE = 600 * 1024          # 全局 600 KB/s
CHUNK = 16 * 1024

_size = os.path.getsize(FILE)
_lock = threading.Lock()
_tokens = [float(RATE)]
_last = [time.time()]

def take(n):
    while True:
        with _lock:
            now = time.time()
            _tokens[0] = min(RATE, _tokens[0] + (now - _last[0]) * RATE)
            _last[0] = now
            if _tokens[0] >= n:
                _tokens[0] -= n
                return
            need = (n - _tokens[0]) / RATE
        time.sleep(min(0.05, max(0.001, need)))

def handle(conn):
    try:
        conn.settimeout(10)
        req = b""
        while b"\r\n\r\n" not in req:
            b = conn.recv(4096)
            if not b: return
            req += b
        lines = req.split(b"\r\n")
        rng = None
        for line in lines[1:]:
            if line.lower().startswith(b"range:"):
                rng = line.split(b"=", 1)[1].strip()
        start, end = 0, _size - 1
        code = "200 OK"
        if rng:
            part = rng.decode().split("-")
            start = int(part[0]) if part[0] else 0
            end = int(part[1]) if len(part) > 1 and part[1] else _size - 1
            end = min(end, _size - 1); code = "206 Partial Content"
        length = end - start + 1
        head = ("HTTP/1.1 %s\r\nContent-Length: %d\r\nContent-Type: video/mp4\r\n"
                "Accept-Ranges: bytes\r\nContent-Range: bytes %d-%d/%d\r\nConnection: close\r\n\r\n"
                % (code, length, start, end, _size))
        conn.sendall(head.encode())
        data = open(FILE, "rb")
        data.seek(start)
        sent = 0
        while sent < length:
            n = min(CHUNK, length - sent)
            buf = data.read(n)
            if not buf: break
            take(len(buf))
            conn.sendall(buf)
            sent += len(buf)
    except Exception as e:
        print("err", e, flush=True)
    finally:
        try: conn.close()
        except Exception: pass

def serve():
    s = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    s.bind(("127.0.0.1", PORT)); s.listen(32)
    print("GLOBAL SLOW READY port=%d size=%d rate=%dKB/s" % (PORT, _size, RATE // 1024), flush=True)
    while True:
        c, _ = s.accept()
        threading.Thread(target=handle, args=(c,), daemon=True).start()

if __name__ == "__main__":
    serve()
