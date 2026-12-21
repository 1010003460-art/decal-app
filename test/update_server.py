#!/usr/bin/env python3
"""临时更新服务器：把 dist/update/ 下的 update.json 和 APK 通过局域网提供给手机下载。

用法：python test/update_server.py [--port 8765]
一般不用手动跑：test/publish_update.py 发布完会自动在后台拉起它（端口已在监听就跳过）。
"""
import argparse
import http.server
import os
import socket
import sys
import time

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
UPDATE_DIR = os.path.join(ROOT, 'dist', 'update')


def lan_ip():
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        s.connect(('8.8.8.8', 80))
        return s.getsockname()[0]
    except Exception:
        return '127.0.0.1'
    finally:
        s.close()


class Handler(http.server.SimpleHTTPRequestHandler):
    # HTTP/1.1：带 Content-Length 的长连接，末尾不会因为连接立即关闭被客户端判成提前 EOF
    protocol_version = 'HTTP/1.1'

    def __init__(self, *a, **kw):
        super().__init__(*a, directory=UPDATE_DIR, **kw)

    def end_headers(self):
        # update.json 不能缓存，否则手机永远看到旧版本
        self.send_header('Cache-Control', 'no-store')
        super().end_headers()

    def log_message(self, fmt, *args):
        sys.stderr.write(time.strftime('[%H:%M:%S] ') + (fmt % args) + '\n')
        sys.stderr.flush()


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--port', type=int, default=8765)
    args = ap.parse_args()
    os.makedirs(UPDATE_DIR, exist_ok=True)
    http.server.ThreadingHTTPServer.allow_reuse_address = True
    srv = http.server.ThreadingHTTPServer(('0.0.0.0', args.port), Handler)
    ip = lan_ip()
    print('更新服务已启动: http://%s:%d/  (目录 %s)' % (ip, args.port, UPDATE_DIR), flush=True)
    print('手机同一 Wi-Fi 下把 App 的「更新服务器地址」设成上面的地址即可。', flush=True)
    try:
        srv.serve_forever()
    except KeyboardInterrupt:
        pass


if __name__ == '__main__':
    main()
