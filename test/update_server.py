#!/usr/bin/env python3
"""临时更新服务器：把 dist/update/ 下的 update.json 和 APK 通过局域网提供给手机下载。

用法：python test/update_server.py [--port 8765]
一般不用手动跑：test/publish_update.py 发布完会自动在后台拉起它（端口已在监听就跳过）。
同时在同一个 UDP 端口应答「DECAL_DISCOVER_V1」广播，App 在电脑 IP 变化时能自动找到本服务。
"""
import argparse
import http.server
import json
import os
import socket
import sys
import threading
import time

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
UPDATE_DIR = os.path.join(ROOT, 'dist', 'update')
DISCOVERY_MAGIC = b'DECAL_DISCOVER_V1'


def lan_ip():
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        s.connect(('8.8.8.8', 80))
        return s.getsockname()[0]
    except Exception:
        return '127.0.0.1'
    finally:
        s.close()


def ip_toward(peer_ip):
    """本机到 peer 的出口网卡 IP（Android 模拟器经 NAT 过来时回退到 lan_ip）。"""
    if peer_ip.startswith('10.0.2.'):
        return lan_ip()
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        s.connect((peer_ip, 9))
        return s.getsockname()[0]
    except Exception:
        return lan_ip()
    finally:
        s.close()


def discovery_loop(port, http_port):
    """UDP 广播应答：手机问「更新服务在哪」，回当前地址 + 最新 build 号。"""
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    try:
        s.bind(('0.0.0.0', port))
    except Exception as e:
        sys.stderr.write('UDP 自动发现端口绑定失败(%d): %s\n' % (port, e))
        sys.stderr.flush()
        return
    sys.stderr.write('UDP 自动发现已启动: 端口 %d\n' % port)
    sys.stderr.flush()
    while True:
        try:
            data, peer = s.recvfrom(1024)
        except Exception:
            continue
        if not data.startswith(DISCOVERY_MAGIC):
            continue
        code = 0
        try:
            with open(os.path.join(UPDATE_DIR, 'update.json'), encoding='utf-8') as f:
                code = int(json.load(f).get('versionCode', 0))
        except Exception:
            pass
        payload = json.dumps({
            'service': 'decal-update',
            'base': 'http://%s:%d/' % (ip_toward(peer[0]), http_port),
            'versionCode': code,
        }).encode('utf-8')
        try:
            s.sendto(payload, peer)
        except Exception:
            pass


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
        sys.stderr.write('[%s] %s ' % (time.strftime('%H:%M:%S'), self.client_address[0]) + (fmt % args) + '\n')
        sys.stderr.flush()


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--port', type=int, default=8765)
    args = ap.parse_args()
    os.makedirs(UPDATE_DIR, exist_ok=True)
    http.server.ThreadingHTTPServer.allow_reuse_address = True
    srv = http.server.ThreadingHTTPServer(('0.0.0.0', args.port), Handler)
    threading.Thread(target=discovery_loop, args=(args.port, args.port), daemon=True).start()
    ip = lan_ip()
    print('更新服务已启动: http://%s:%d/  (目录 %s)' % (ip, args.port, UPDATE_DIR), flush=True)
    print('App 会自动广播发现本服务；连不上时也可在 App 里手动填上面的地址。', flush=True)
    try:
        srv.serve_forever()
    except KeyboardInterrupt:
        pass


if __name__ == '__main__':
    main()
