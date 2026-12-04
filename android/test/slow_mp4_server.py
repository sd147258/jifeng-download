# -*- coding: utf-8 -*-
"""带限速的 Range 服务器，用来稳定复现「边下边播」。"""
import os, re, socket, threading, time

HERE = os.path.dirname(os.path.abspath(__file__))
FILE = os.path.join(HERE, "big.mp4")
PORT = 8790
RATE = 120 * 1024          # 每条连接 120 KB/s
CHUNK = 8 * 1024

data = open(FILE, "rb").read()
size = len(data)
print("slow server file=%d bytes port=%d rate=%dKB/s" % (size, PORT, RATE // 1024), flush=True)


def serve(conn):
    try:
        req = b""
        while b"\r\n\r\n" not in req:
            b = conn.recv(4096)
            if not b:
                return
            req += b
        head = req.split(b"\r\n\r\n")[0].decode("latin-1")
        first = head.split("\r\n")[0]
        rng = None
        m = re.search(r"Range:\s*bytes=(\d+)-(\d*)", head, re.I)
        if m:
            a = int(m.group(1))
            b = int(m.group(2)) if m.group(2) else size - 1
            rng = (a, min(b, size - 1))
        if rng:
            a, b = rng
            body = data[a:b + 1]
            hdr = ("HTTP/1.1 206 Partial Content\r\nContent-Type: video/mp4\r\n"
                   "Accept-Ranges: bytes\r\nContent-Range: bytes %d-%d/%d\r\n"
                   "Content-Length: %d\r\nConnection: close\r\n\r\n" % (a, b, size, len(body)))
            conn.sendall(hdr.encode())
            pos = 0
            while pos < len(body):
                n = min(CHUNK, len(body) - pos)
                conn.sendall(body[pos:pos + n])
                pos += n
                time.sleep(n / float(RATE))
        else:
            hdr = ("HTTP/1.1 200 OK\r\nContent-Type: video/mp4\r\n"
                   "Accept-Ranges: bytes\r\nContent-Length: %d\r\nConnection: close\r\n\r\n" % size)
            conn.sendall(hdr.encode())
            pos = 0
            while pos < size:
                n = min(CHUNK, size - pos)
                conn.sendall(data[pos:pos + n])
                pos += n
                time.sleep(n / float(RATE))
    except Exception:
        pass
    finally:
        try:
            conn.close()
        except Exception:
            pass


s = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
s.bind(("127.0.0.1", PORT))
s.listen(16)
print("slow range server ready on %d" % PORT, flush=True)
while True:
    c, _ = s.accept()
    threading.Thread(target=serve, args=(c,), daemon=True).start()
