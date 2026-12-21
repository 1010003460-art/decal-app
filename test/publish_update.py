#!/usr/bin/env python3
"""一键发布更新：自增版本号 → 打包 debug APK → 写 dist/update/{update.json,index.html,decal-latest.apk}
→ 确保临时局域网更新服务在跑（并打印手机要填的地址）。

用法：
  python test/publish_update.py -m "更新说明"
  python test/publish_update.py -m "界面优化" --name 1.1
  python test/publish_update.py --no-build -m "只重发当前包"
  python test/publish_update.py -m "说明" --install      # 顺便 adb 装到当前连接的设备/模拟器

手机（同一 Wi-Fi）打开 App → 点「检查更新」（空态页或底部「更新」）→ 发现新版本 → 立即下载 → 系统安装。
App 默认服务器地址在打包时写入 BuildConfig.UPDATE_BASE_URL（来自 dist/update_base.txt），
也可以在 App 的更新对话框里点「服务器地址」手动改（存 SharedPreferences）。
"""
import argparse
import datetime
import hashlib
import json
import os
import shutil
import socket
import subprocess
import sys
import time

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
UPDATE_DIR = os.path.join(ROOT, 'dist', 'update')
VERSION_FILE = os.path.join(ROOT, 'version.properties')
BUILD_GRADLE = os.path.join(ROOT, 'androidApp', 'build.gradle.kts')
APK_SRC = os.path.join(ROOT, 'androidApp', 'build', 'outputs', 'apk', 'debug', 'androidApp-debug.apk')


def lan_ip():
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        s.connect(('8.8.8.8', 80))
        return s.getsockname()[0]
    except Exception:
        return '127.0.0.1'
    finally:
        s.close()


def read_version():
    code, name = 1, '1.0'
    if os.path.exists(VERSION_FILE):
        for line in open(VERSION_FILE, encoding='utf-8'):
            kv = line.strip().split('=', 1)
            if len(kv) != 2:
                continue
            if kv[0].strip() == 'VERSION_CODE':
                code = int(kv[1].strip())
            elif kv[0].strip() == 'VERSION_NAME':
                name = kv[1].strip()
    return code, name


def write_version(code, name):
    with open(VERSION_FILE, 'w', encoding='utf-8', newline='\n') as f:
        f.write('VERSION_CODE=%d\nVERSION_NAME=%s\n' % (code, name))


def build_apk():
    gradle = 'gradlew.bat' if os.name == 'nt' else './gradlew'
    t0 = time.time()
    p = subprocess.run([gradle, ':androidApp:assembleDebug'], cwd=ROOT,
                       stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                       encoding='utf-8', errors='replace')
    out = p.stdout or ''
    if p.returncode != 0:
        print(out[-4000:])
        sys.exit('gradle 打包失败 (exit %d)' % p.returncode)
    if not os.path.exists(APK_SRC):
        sys.exit('没找到 APK: %s' % APK_SRC)
    print('打包完成 %.1fs: %s' % (time.time() - t0, APK_SRC))


def sha256_of(path):
    h = hashlib.sha256()
    with open(path, 'rb') as f:
        for chunk in iter(lambda: f.read(1 << 20), b''):
            h.update(chunk)
    return h.hexdigest()


def port_open(port):
    s = socket.socket()
    s.settimeout(0.5)
    try:
        s.connect(('127.0.0.1', port))
        return True
    except Exception:
        return False
    finally:
        s.close()


def ensure_server(port):
    if port_open(port):
        return False
    server_py = os.path.join(ROOT, 'test', 'update_server.py')
    os.makedirs(UPDATE_DIR, exist_ok=True)
    logf = open(os.path.join(UPDATE_DIR, 'server.log'), 'ab')
    flags = 0
    if os.name == 'nt':
        flags = subprocess.DETACHED_PROCESS | subprocess.CREATE_NEW_PROCESS_GROUP | subprocess.CREATE_NO_WINDOW
    subprocess.Popen([sys.executable, server_py, '--port', str(port)], cwd=ROOT,
                     stdin=subprocess.DEVNULL, stdout=logf, stderr=logf,
                     creationflags=flags, close_fds=True)
    for _ in range(25):
        if port_open(port):
            return True
        time.sleep(0.2)
    sys.exit('更新服务启动失败，可手动运行: python test/update_server.py --port %d' % port)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('-m', '--notes', default='')
    ap.add_argument('--name', default='', help='版本名（不给则沿用 version.properties）')
    ap.add_argument('--no-build', action='store_true', help='不重新打包，直接发布现有 APK')
    ap.add_argument('--port', type=int, default=8765)
    ap.add_argument('--install', action='store_true', help='发布后顺便 adb install -r 到当前设备')
    ap.add_argument('--no-bump', action='store_true', help='不自增版本号')
    args = ap.parse_args()

    code, name = read_version()
    if not args.no_bump:
        code += 1
    if args.name:
        name = args.name
    write_version(code, name)

    ip = lan_ip()
    base = 'http://%s:%d/' % (ip, args.port)
    os.makedirs(UPDATE_DIR, exist_ok=True)
    with open(os.path.join(ROOT, 'dist', 'update_base.txt'), 'w', encoding='utf-8', newline='\n') as f:
        f.write(base)

    if not args.no_build:
        build_apk()

    dest = os.path.join(UPDATE_DIR, 'decal-latest.apk')
    shutil.copyfile(APK_SRC, dest + '.tmp')
    os.replace(dest + '.tmp', dest)
    size = os.path.getsize(dest)
    digest = sha256_of(dest)

    manifest = {
        'versionCode': code,
        'versionName': name,
        'apk': 'decal-latest.apk',
        'size': size,
        'sha256': digest,
        'notes': args.notes,
        'publishedAt': datetime.datetime.now().astimezone().isoformat(timespec='seconds'),
    }
    with open(os.path.join(UPDATE_DIR, 'update.json'), 'w', encoding='utf-8', newline='\n') as f:
        json.dump(manifest, f, ensure_ascii=False, indent=2)

    html = ('<!doctype html><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">'
            '<title>贴花更新</title><body style="background:#111316;color:#e3e8ee;font-family:sans-serif;padding:24px">'
            '<h2>贴花 · 更新服务</h2><p>最新版本 v%s（build %d）</p><p style="color:#8b939f">%s</p>'
            '<p><a style="color:#2fb6c8" href="decal-latest.apk">直接下载 APK（%.1f MB）</a></p>'
            '<p style="color:#8b939f;font-size:13px">在 App 里点「检查更新」可自动下载安装；本页仅供浏览器直下。</p></body>'
            % (name, code, (args.notes or '').replace('<', '&lt;'), size / 1048576.0))
    with open(os.path.join(UPDATE_DIR, 'index.html'), 'w', encoding='utf-8', newline='\n') as f:
        f.write(html)

    started = ensure_server(args.port)
    print('发布完成: v%s (build %d)  %.1f MB  sha256=%s…' % (name, code, size / 1048576.0, digest[:12]))
    print('更新服务: %s %s' % (base, '(已启动)' if started else '(已在运行)'))
    print('手机打开 App → 空态页「检查更新」或底部「更新」即可；同一 Wi-Fi，首次可能需在 Windows 防火墙允许 Python。')
    if args.install:
        adb = os.path.join(os.environ.get('ANDROID_HOME', ''), 'platform-tools', 'adb.exe' if os.name == 'nt' else 'adb')
        if not os.path.exists(adb):
            adb = 'adb'
        r = subprocess.run([adb, 'install', '-r', dest], stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                           encoding='utf-8', errors='replace')
        print((r.stdout or '').strip())


if __name__ == '__main__':
    main()
