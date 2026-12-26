#!/usr/bin/env python3
"""Receive APK updates from OpenUpdate through a USB ADB reverse connection."""

import argparse
import contextlib
import hashlib
import hmac
import os
import re
import secrets
import shutil
import subprocess
import tempfile
from urllib.error import HTTPError, URLError
from urllib.parse import parse_qs, urlencode, urlsplit
from urllib.request import HTTPRedirectHandler, ProxyHandler, Request, build_opener
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from threading import Lock
from pathlib import Path

APP = "io.github.opensourceupdater"
DEVICE_PORT = 27183
MAX_APK = 1_500_000_000
PLAY_HOST = "play.google.com"
STORE_PAGE_LIMIT = 5_000_000
PACKAGE_ID = re.compile(r"[A-Za-z][A-Za-z0-9_]*(?:\.[A-Za-z][A-Za-z0-9_]*)+")
SHA256 = re.compile(r"[a-f0-9]{64}")


def run(command, *, timeout=30):
    return subprocess.run(command, check=True, capture_output=True, text=True, timeout=timeout).stdout


def find_aapt2():
    available = shutil.which("aapt2")
    if available:
        return available
    candidates = (
        os.environ.get("ANDROID_HOME"),
        os.environ.get("ANDROID_SDK_ROOT"),
        Path.home() / "Library/Android/sdk",
        Path.home() / "Android/Sdk",
    )
    for root in filter(None, candidates):
        versions = Path(root, "build-tools")
        if versions.is_dir():
            stable = (item for item in versions.iterdir() if re.fullmatch(r"[0-9.]+", item.name))
            for item in sorted(stable, key=lambda p: tuple(map(int, p.name.split("."))), reverse=True):
                tool = item / ("aapt2.exe" if os.name == "nt" else "aapt2")
                if tool.is_file():
                    return str(tool)
    raise RuntimeError("找不到 aapt2。请安装 Android SDK Build Tools 或传入 --aapt2。")


def selected_device(serial):
    devices = run(["adb", "devices", "-l"]).splitlines()[1:]
    online_usb = [line.split()[0] for line in devices if line.strip()
                  and line.split()[1] == "device" and " usb:" in line]
    if serial:
        if serial not in online_usb:
            raise RuntimeError("指定设备未通过 USB 连接或尚未授权 ADB。")
        return serial
    if len(online_usb) != 1:
        raise RuntimeError("请连接一台已授权的 USB 设备，或通过 --serial 指定设备。")
    return online_usb[0]


class PlayRedirects(HTTPRedirectHandler):
    def redirect_request(self, request, fp, code, message, headers, new_url):
        parsed = urlsplit(new_url)
        if parsed.scheme != "https" or parsed.netloc != PLAY_HOST:
            return None
        return super().redirect_request(request, fp, code, message, headers, new_url)


class UpdateRequests(BaseHTTPRequestHandler):
    def log_message(self, *_):
        pass

    def setup(self):
        super().setup()
        self.connection.settimeout(45)

    def respond(self, code, message):
        body = message.encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "text/plain; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def authenticated(self):
        token = self.headers.get("Authorization", "").encode("latin-1")
        return hmac.compare_digest(token, ("Bearer " + self.server.token).encode("ascii"))

    def do_GET(self):
        endpoint = urlsplit(self.path)
        if endpoint.path != "/store" or not self.authenticated():
            self.respond(403, "ADB 配对无效")
            return
        params = parse_qs(endpoint.query)
        package = params.get("package", [""])[0]
        country = params.get("country", [""])[0]
        if (params.get("market") != ["play"] or not PACKAGE_ID.fullmatch(package)
                or country not in ("US", "TW")):
            self.respond(400, "商店查询参数无效")
            return
        query = urlencode({"id": package, "hl": "en", "gl": country})
        address = f"https://{PLAY_HOST}/store/apps/details?{query}"
        headers = {"User-Agent": "Mozilla/5.0", "Accept-Encoding": "identity"}
        try:
            client = build_opener(
                ProxyHandler({"https": self.server.store_proxy}), PlayRedirects()
            )
            with client.open(Request(address, headers=headers), timeout=5) as response:
                status, location = response.status, response.url
                body = response.read(STORE_PAGE_LIMIT + 1)
            if len(body) > STORE_PAGE_LIMIT:
                self.respond(502, "商店页面过大")
                return
        except HTTPError as error:
            status, location, body = error.code, error.url, b""
            error.close()
        except (URLError, OSError):
            self.respond(502, "Google Play 暂时无法访问")
            return
        if urlsplit(location).netloc != PLAY_HOST:
            self.respond(502, "Google Play 列表暂不可用")
            return
        self.send_response(200)
        self.send_header("X-Store-Status", str(status))
        self.send_header("X-Store-URL", location)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_POST(self):
        if self.path != "/update" or not self.authenticated():
            self.respond(403, "ADB 配对无效")
            return
        package = self.headers.get("X-Package", "")
        size = self.headers.get("Content-Length", "")
        code = self.headers.get("X-Version-Code", "")
        digest = self.headers.get("X-APK-SHA256", "")
        if (not PACKAGE_ID.fullmatch(package) or not size.isascii() or not size.isdecimal()
                or len(size) > 10 or not 0 < int(size) <= MAX_APK or not code.isascii()
                or not code.isdecimal() or len(code) > 19 or not SHA256.fullmatch(digest)):
            self.respond(400, "APK 更新信息无效")
            return

        if not self.server.install_lock.acquire(blocking=False):
            self.respond(409, "正在安装另一项更新")
            return
        try:
            current = self.installed_code(package)
            if current is None or current >= int(code):
                self.respond(409, "设备上没有此应用，或已安装同版或更新版本")
                return
            with tempfile.TemporaryDirectory(prefix="openupdate-") as directory:
                apk = Path(directory) / "update.apk"
                self.receive(apk, int(size), digest)
                manifest = run([self.server.aapt2, "dump", "badging", str(apk)])
                version_line = next((line for line in manifest.splitlines() if line.startswith("package:")), "")
                identity = re.search(r"name='([^']+)'\s+versionCode='([0-9]+)'", version_line)
                if (not identity or identity[1] != package
                        or int(identity[2]) != (int(code) & 0xFFFFFFFF)):
                    raise RuntimeError("APK 包名或版本号与更新记录不符")
                if self.installed_code(package) != current:
                    raise RuntimeError("安装前检测到目标应用版本已变化，请刷新后重试")
                output = run([*self.server.adb, "install", "-r", "--user",
                              self.server.user, str(apk)], timeout=300)
                if "Success" not in output or self.installed_code(package) != int(code):
                    raise RuntimeError("ADB 未确认目标版本已安装")
            print(f"已通过 USB 更新 {package}（{current} → {code}）", flush=True)
            self.respond(200, "Success")
        except subprocess.CalledProcessError as exc:
            result = (exc.stderr or exc.stdout or "ADB 操作失败").strip()
            self.respond(422, result[-350:])
        except (RuntimeError, OSError, subprocess.TimeoutExpired) as exc:
            self.respond(422, str(exc)[:350])
        finally:
            self.server.install_lock.release()

    def installed_code(self, package):
        listing = run([*self.server.adb, "shell", "cmd", "package", "list", "packages",
                       "--show-versioncode", "--user", self.server.user, package])
        match = re.search(rf"^package:{re.escape(package)} versionCode:([0-9]+)$", listing, re.M)
        return int(match[1]) if match else None

    def receive(self, apk, size, expected):
        digest = hashlib.sha256()
        with apk.open("wb") as output:
            while size:
                data = self.rfile.read(min(size, 128 * 1024))
                if not data:
                    raise RuntimeError("USB 传输提前结束")
                output.write(data)
                digest.update(data)
                size -= len(data)
        if not hmac.compare_digest(digest.hexdigest(), expected):
            raise RuntimeError("USB 传输的 APK 校验失败")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", help="USB ADB 设备序列号")
    parser.add_argument("--aapt2", help="aapt2 的绝对路径")
    parser.add_argument("--store-proxy", default="http://127.0.0.1:7897",
                        help="查询 Google Play 公共页面使用的 HTTP 代理")
    args = parser.parse_args()
    try:
        adb = ["adb", "-s", selected_device(args.serial)]
        user = run([*adb, "shell", "am", "get-current-user"]).strip()
        if not user.isdecimal() or not run([*adb, "shell", "pm", "path", "--user", user, APP]).strip():
            raise RuntimeError("请先在当前 Android 用户中安装「开源更新」。")
        aapt2 = args.aapt2 or find_aapt2()
        token = secrets.token_hex(32)
        with ThreadingHTTPServer(("127.0.0.1", 0), UpdateRequests) as server, contextlib.ExitStack() as cleanup:
            server.adb, server.user, server.aapt2, server.token = adb, user, aapt2, token
            server.store_proxy = args.store_proxy
            server.install_lock = Lock()
            endpoint = f"tcp:{DEVICE_PORT}"
            run([*adb, "reverse", "--no-rebind", endpoint, f"tcp:{server.server_port}"])
            cleanup.callback(subprocess.run, [*adb, "reverse", "--remove", endpoint],
                             capture_output=True, timeout=5)
            receiver = [*adb, "shell", "am", "broadcast", "--user", user,
                        "-n", f"{APP}/.AdbPairingReceiver", "--es", "token", token]
            cleanup.callback(subprocess.run, [*receiver, "-a", f"{APP}.ADB_UNPAIR"],
                             capture_output=True, timeout=5)
            paired = run([*receiver, "-a", f"{APP}.ADB_PAIR"])
            if "result=1" not in paired:
                raise RuntimeError("手机端配对失败。请确认已安装支持 USB ADB 的版本。")
            print("USB ADB 已连接。请在手机开源更新的设置中启用「USB ADB 安装」，再开始更新。", flush=True)
            server.serve_forever()
    except KeyboardInterrupt:
        return
    except (RuntimeError, OSError, subprocess.SubprocessError) as exc:
        parser.exit(1, f"{exc}\n")


if __name__ == "__main__":
    main()
