#!/usr/bin/env python3
"""Jinkra MC DevLoop 控制台（本地网页 UI 后端，零依赖）。

    python tools/devloop_ui.py            # 启动并自动打开浏览器 http://127.0.0.1:25600
    python tools/devloop_ui.py --no-open

功能：状态总览、一键/保存即重载、启动停止重启、实时日志、命令控制台、GameTest、截图、动态时间线。
命令行 / Agent（MCP）的操作也会推送到这里显示。
"""
import argparse
import json
import mimetypes
import queue
import sys
import threading
import time
import traceback
import urllib.request
import webbrowser
from collections import deque
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from types import SimpleNamespace

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
import devloop as dl  # noqa: E402

UI_DIR = HERE / "ui"


# ----------------------------------------------------------------------------- 事件中心

class Hub:
    """UI 自己的事件流：动态(activity)、任务(job)、游戏日志/事件(game)。"""

    def __init__(self):
        self.lock = threading.Lock()
        self.seq = 0
        self.history = deque(maxlen=3000)
        self.subs = set()

    def push(self, kind, **data):
        with self.lock:
            self.seq += 1
            item = {"seq": self.seq, "time": int(time.time() * 1000), "kind": kind, **data}
            self.history.append(item)
            subs = list(self.subs)
        for q in subs:
            try:
                q.put_nowait(item)
            except queue.Full:
                pass
        return item

    def activity(self, text, level="info", source="ui", detail=None):
        return self.push("activity", text=text, level=level, source=source, detail=detail)

    def subscribe(self):
        q = queue.Queue(maxsize=5000)
        with self.lock:
            self.subs.add(q)
            backlog = list(self.history)
        return q, backlog

    def unsubscribe(self, q):
        with self.lock:
            self.subs.discard(q)


# ----------------------------------------------------------------------------- 核心状态

class App:
    def __init__(self, root):
        self.root = root
        self.cfg = dl.load_config(root)
        names, _ = dl.list_targets(root)
        raw = dl.load_raw_config(root).get("targets", {})
        self.targets = [{"name": n, "sides": list((raw.get(n) or {}).get("runDirs", {"client": 1, "server": 1}).keys())}
                        for n in names]
        self.hub = Hub()
        self.job_lock = threading.Lock()
        self.job = None            # 当前任务 {name, started, stage}
        self.auto_reload = True
        self.reloads = deque(maxlen=50)
        self.last_test = None
        self.last_screenshot = None
        self.status_cache = {"running": False}
        self.pending_change = None  # (时间, 文件列表)
        self.last_external = 0      # 命令行/Agent 最近一次上报时间

    # ---- 工具
    def ns(self, **kw):
        base = dict(side=None, no_build=False, classes="true", resources="auto", data="auto",
                    command="", wait=0, as_=None, target="client", until_world=True, timeout=600)
        base.update(kw)
        return SimpleNamespace(**base)

    def module_dir(self):
        return dl.module_dir(self.root, self.cfg)

    # ---- 任务：同一时间只运行一个，结果推送到 UI
    def run_job(self, name, label, fn, background=True):
        if not self.job_lock.acquire(blocking=False):
            return {"ok": False, "error": f"正在执行「{self.job['label'] if self.job else '任务'}」，请稍候"}

        def work():
            self.job = {"name": name, "label": label, "started": time.time(), "stage": None}
            self.hub.push("job", state="started", name=name, label=label)
            try:
                result = fn()
            except dl.NotRunning as e:
                result = {"ok": False, "error": str(e)}
            except Exception as e:
                traceback.print_exc()
                result = {"ok": False, "error": f"{type(e).__name__}: {e}"}
            finally:
                elapsed = time.time() - self.job["started"]
                self.job = None
                self.job_lock.release()
            self.hub.push("job", state="finished", name=name, label=label, result=result,
                          millis=int(elapsed * 1000))
            return result

        if background:
            threading.Thread(target=work, daemon=True).start()
            return {"ok": True, "started": True}
        return work()

    def stage(self, stage, state, **extra):
        if self.job:
            self.job["stage"] = stage
        self.hub.push("stage", stage=stage, state=state, **extra)

    # ---- 重载
    def do_reload(self, trigger="手动", files=None, build=True):
        def fn():
            if files:
                names = ", ".join(Path(f).name for f in files[:3]) + (f" 等 {len(files)} 个文件" if len(files) > 3 else "")
                self.hub.activity(f"检测到修改：{names}，开始重载", source="watch")
            else:
                self.hub.activity(f"开始重载（{trigger}）")
            result = {"ok": True, "trigger": trigger, "time": int(time.time() * 1000)}
            if build:
                self.stage("build", "running")
                b = dl.run_gradle(self.root, [dl.gradle_task(self.cfg, "devloopBuild")], cfg=self.cfg)
                b.pop("_all", None)
                result["build"] = b
                self.stage("build", "ok" if b["ok"] else "error", millis=b["millis"], errors=b["errors"])
                if not b["ok"]:
                    result["ok"] = False
                    n = len(b["errors"])
                    self.hub.activity(f"编译失败：{n} 个错误" if n else "编译失败", level="error",
                                      detail=b["errors"] or b["output"])
                    self.reloads.appendleft(result)
                    return result
            else:
                self.stage("build", "skipped")
            s = dl.load_session(self.root, self.cfg)
            if not s:
                result.update(ok=False, error="游戏未运行：已完成编译，启动游戏后会直接使用新代码")
                self.stage("swap", "skipped")
                self.hub.activity(result["error"], level="warn")
                self.reloads.appendleft(result)
                return result
            self.stage("swap", "running")
            r = dl.api(s, "POST", "/reload", {"classes": "true", "resources": "auto", "data": "auto"})
            result["reload"] = r
            c = r.get("classes", {})
            self.stage("swap", "ok" if c.get("ok", True) else "error", millis=c.get("millis"),
                       redefined=c.get("redefined", []), failed=c.get("failed", []))
            for key in ("resources", "data"):
                v = r.get(key, {})
                self.stage(key, "skipped" if v.get("skipped") else ("ok" if v.get("ok") else "error"),
                           millis=v.get("millis"), error=v.get("error"))
            result["ok"] = bool(r.get("ok"))
            result["needsRestart"] = bool(r.get("needsRestart"))
            n = len(c.get("redefined", []))
            parts = [f"替换 {n} 个类"]
            if r.get("changedResources"):
                parts.append(f"资源 {len(r['changedResources'])} 个")
            if result["needsRestart"]:
                self.hub.activity("部分修改无法热替换，需要重启游戏：" + "；".join(
                    f"{f['class'].split('.')[-1]}" for f in c.get("failed", [])), level="warn", detail=c.get("failed"))
            elif result["ok"]:
                total = (result.get("build", {}).get("millis") or 0) + (r.get("millis") or 0)
                self.hub.activity(f"重载完成：{'，'.join(parts)}（共 {total / 1000:.1f}s）", level="success")
            else:
                self.hub.activity("重载出错：" + str(r.get("error") or r.get("resources", {}).get("error")
                                                    or r.get("data", {}).get("error")), level="error")
            self.reloads.appendleft(result)
            return result

        return self.run_job("reload", "重载", fn)

    def set_target(self, name):
        if self.job:
            return {"ok": False, "error": "有任务正在执行，请稍后再切换平台"}
        try:
            cfg = dl.load_config(self.root, name)
        except SystemExit as e:
            return {"ok": False, "error": str(e)}
        self.cfg = cfg
        self.status_cache = {"running": False}
        self.last_test = None
        self.pending_change = None
        self.hub.activity(f"切换到平台：{name}")
        self.hub.push("status", status=self.snapshot())
        return {"ok": True, "target": name}

    def default_side(self):
        sides = list(self.cfg["runDirs"].keys())
        return "client" if "client" in sides else sides[0]

    def do_start(self, target=None):
        target = target or self.default_side()
        if target == "server" and not dl.eula_marker(self.root).exists():
            eula = dl.module_dir(self.root, self.cfg) / self.cfg["runDirs"].get("server", "run") / "eula.txt"
            if not (eula.exists() and "eula=true" in eula.read_text(encoding="utf-8", errors="replace")):
                return {"ok": False, "needsEula": True,
                        "error": "启动服务端需要先同意 Minecraft EULA（https://aka.ms/MinecraftEULA）"}

        def fn():
            self.hub.activity(f"正在启动{'客户端' if target == 'client' else '服务端'}（首次约 1~3 分钟）…")
            r = dl.cmd_start(self.ns(target=target, wait=True, until_world=(target == "client"), timeout=900),
                             self.root, self.cfg)
            if r.get("ok"):
                self.hub.activity("游戏已就绪" + ("，已进入测试世界" if target == "client" else ""), level="success")
            else:
                self.hub.activity("启动失败：" + str(r.get("error")), level="error", detail=r.get("output"))
            return r

        return self.run_job("start", "启动游戏", fn)

    def do_stop(self, wait=False):
        s = dl.load_session(self.root, self.cfg)
        if not s:
            return {"ok": False, "error": "游戏未运行"}
        r = dl.api(s, "POST", "/stop", timeout=15)
        self.hub.activity("已请求关闭游戏")
        if wait:
            pid = s.get("pid")
            for _ in range(90):
                time.sleep(1)
                try:
                    dl.api(s, "GET", "/status", timeout=2)
                except dl.NotRunning:
                    return r
        return r

    def do_restart(self):
        side = (dl.load_session(self.root, self.cfg) or {}).get("side", self.default_side())

        def fn():
            self.hub.activity("重启游戏：先关闭…")
            try:
                self.do_stop(wait=True)
            except dl.NotRunning:
                pass
            time.sleep(2)
            self.hub.activity("重新启动（会自动回到测试存档）…")
            r = dl.cmd_start(self.ns(target=side, wait=True, until_world=(side == "client"), timeout=900),
                             self.root, self.cfg)
            self.hub.activity("重启完成" if r.get("ok") else "重启失败：" + str(r.get("error")),
                              level="success" if r.get("ok") else "error")
            return r

        return self.run_job("restart", "重启游戏", fn)

    def do_test(self):
        def fn():
            self.hub.activity("运行 GameTest（独立无界面服务器，不影响当前游戏）…")
            r = dl.cmd_test(self.ns(), self.root, self.cfg)
            r["time"] = int(time.time() * 1000)
            self.last_test = r
            if "total" in r:
                lvl = "success" if r["ok"] else "error"
                self.hub.activity(f"GameTest：{r['passed']}/{r['total']} 通过", level=lvl)
            else:
                self.hub.activity("GameTest 未能运行：" + str(r.get("error")), level="error", detail=r.get("output"))
            return r

        return self.run_job("test", "运行测试", fn)

    def do_command(self, command, as_=None):
        s = dl.load_session(self.root, self.cfg)
        body = {"command": command}
        if as_:
            body["as"] = as_
        r = dl.api(s, "POST", "/command", body)
        self.hub.push("command", command=command, result=r, source="ui")
        return r

    def do_screenshot(self):
        s = dl.load_session(self.root, self.cfg, "client")
        r = dl.api(s, "POST", "/screenshot")
        if r.get("ok"):
            self.last_screenshot = r["path"]
            self.hub.push("screenshot", path=r["path"])
        return r

    # ---- 后台线程：状态轮询
    def status_loop(self):
        while True:
            try:
                st = dl.cmd_status(self.ns(), self.root, self.cfg)
            except Exception as e:
                st = {"running": False, "error": str(e)}
            changed = st.get("running") != self.status_cache.get("running")
            self.status_cache = st
            self.hub.push("status", status=self.snapshot())
            if changed and not st.get("running"):
                self.hub.activity("游戏未运行", level="muted")
            time.sleep(2 if st.get("running") else 3)

    def snapshot(self):
        return {"game": self.status_cache, "job": self.job and {k: self.job[k] for k in ("name", "label", "stage")},
                "autoReload": self.auto_reload, "project": str(self.root), "module": self.cfg["module"],
                "target": self.cfg["target"], "targets": self.targets, "sides": list(self.cfg["runDirs"].keys()),
                "eulaAccepted": dl.eula_marker(self.root).exists()}

    # ---- 后台线程：转发游戏的日志/事件流
    def game_stream_loop(self):
        last_token = None
        last_seq = 0
        while True:
            s = dl.load_session(self.root, self.cfg)
            if not s:
                time.sleep(2)
                continue
            if s["token"] != last_token:
                last_token, last_seq = s["token"], 0
            try:
                url = f"http://127.0.0.1:{s['port']}/events?logs=1&since={max(0, last_seq)}"
                if last_seq == 0:
                    url = f"http://127.0.0.1:{s['port']}/events?logs=1&since=0"
                req = urllib.request.Request(url, headers={"X-DevLoop-Token": s["token"]})
                with urllib.request.urlopen(req, timeout=30) as r:
                    for raw in r:
                        line = raw.decode("utf-8", errors="replace").rstrip("\n")
                        if not line.startswith("data: "):
                            continue
                        e = json.loads(line[6:])
                        last_seq = e.get("seq", last_seq)
                        self.hub.push("game", entry=e)
                        self.on_game_event(e)
            except Exception:
                time.sleep(2)

    def on_game_event(self, e):
        if e.get("type") != "event":
            return
        name, data = e.get("event"), e.get("data")
        # 非本 UI 发起的重载（游戏内 /dev reload、命令行、Agent）也显示出来
        external_recent = time.time() - self.last_external < 120
        if name == "reload.finished" and not (self.job and self.job["name"] == "reload") and not external_recent:
            d = data or {}
            lvl = "success" if d.get("ok") else ("warn" if d.get("needsRestart") else "error")
            self.hub.activity(f"外部触发的重载：替换 {d.get('redefined', 0)} 个类"
                              + ("，需要重启" if d.get("needsRestart") else ""), level=lvl, source="game")
        elif name == "world.joined":
            self.hub.activity("已进入世界", level="success", source="game")
        elif name == "server.started":
            self.hub.activity("服务器已启动", source="game")

    # ---- 后台线程：保存即重载
    def watch_loop(self):
        src = self.module_dir() / "src"
        snap = self.scan(src)
        while True:
            time.sleep(0.7)
            if self.module_dir() / "src" != src:  # 切换了平台
                src = self.module_dir() / "src"
                snap = self.scan(src)
                continue
            now = self.scan(src)
            if now != snap:
                changed = [k for k in set(now) | set(snap) if now.get(k) != snap.get(k)]
                snap = now
                self.pending_change = (time.time(), changed)
                self.hub.push("change", files=[str(Path(c).relative_to(src)) for c in changed][:20])
            if self.pending_change and time.time() - self.pending_change[0] > 0.8:
                _, files = self.pending_change
                if not self.auto_reload:
                    self.pending_change = None
                    continue
                if self.job is None:
                    self.pending_change = None
                    if self.status_cache.get("running"):
                        self.do_reload(trigger="保存即重载", files=files)

    @staticmethod
    def scan(src):
        out = {}
        if src.is_dir():
            for p in src.rglob("*"):
                if p.is_file():
                    try:
                        st = p.stat()
                        out[str(p)] = (st.st_mtime_ns, st.st_size)
                    except OSError:
                        pass
        return out


# ----------------------------------------------------------------------------- HTTP

class Handler(BaseHTTPRequestHandler):
    app: App = None
    server_version = "DevLoopUI/0.1"

    def log_message(self, *a):
        pass

    def send_json(self, obj, code=200):
        b = json.dumps(obj, ensure_ascii=False).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(b)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(b)

    def body(self):
        n = int(self.headers.get("Content-Length") or 0)
        return json.loads(self.rfile.read(n).decode("utf-8")) if n else {}

    def local_only(self):
        # 防止其他网站通过浏览器跨站调用本地接口
        origin = self.headers.get("Origin")
        host = (self.headers.get("Host") or "").split(":")[0]
        if host not in ("127.0.0.1", "localhost") or (origin and not origin.startswith(("http://127.0.0.1", "http://localhost"))):
            self.send_json({"ok": False, "error": "仅允许本机访问"}, 403)
            return False
        return True

    def do_GET(self):
        if not self.local_only():
            return
        app = self.app
        path = self.path.split("?")[0]
        if path in ("/", "/index.html"):
            return self.file(UI_DIR / "index.html")
        if path == "/api/state":
            return self.send_json({**app.snapshot(), "reloads": list(app.reloads)[:20],
                                   "lastTest": app.last_test, "hasScreenshot": bool(app.last_screenshot)})
        if path == "/api/events":
            return self.events()
        if path == "/api/screenshot.png":
            p = app.last_screenshot
            return self.file(Path(p)) if p and Path(p).exists() else self.send_json({"ok": False}, 404)
        return self.send_json({"ok": False, "error": "not found"}, 404)

    def do_POST(self):
        if not self.local_only():
            return
        app = self.app
        path = self.path.split("?")[0]
        try:
            b = self.body()
            if path == "/api/reload":
                return self.send_json(app.do_reload(build=b.get("build", True)))
            if path == "/api/start":
                return self.send_json(app.do_start(b.get("side")))
            if path == "/api/target":
                return self.send_json(app.set_target(b.get("target")))
            if path == "/api/accept-eula":
                r = dl.cmd_accept_eula(None, app.root, app.cfg)
                app.hub.activity("已记录：你同意了 Minecraft EULA（仅本机）", level="success")
                return self.send_json(r)
            if path == "/api/stop":
                return self.send_json(app.do_stop())
            if path == "/api/restart":
                return self.send_json(app.do_restart())
            if path == "/api/test":
                return self.send_json(app.do_test())
            if path == "/api/command":
                return self.send_json(app.do_command(b.get("command", ""), b.get("as")))
            if path == "/api/screenshot":
                return self.send_json(app.do_screenshot())
            if path == "/api/settings":
                if "autoReload" in b:
                    app.auto_reload = bool(b["autoReload"])
                    app.hub.activity("保存即重载：" + ("已开启" if app.auto_reload else "已关闭"))
                return self.send_json({"ok": True, "autoReload": app.auto_reload})
            if path == "/api/activity":  # 命令行 / Agent 上报的操作
                app.last_external = time.time()
                app.hub.activity(b.get("text", ""), level=b.get("level", "info"), source=b.get("source", "cli"),
                                 detail=b.get("detail"))
                return self.send_json({"ok": True})
        except dl.NotRunning as e:
            return self.send_json({"ok": False, "error": str(e)})
        except Exception as e:
            traceback.print_exc()
            return self.send_json({"ok": False, "error": f"{type(e).__name__}: {e}"}, 500)
        return self.send_json({"ok": False, "error": "not found"}, 404)

    def file(self, p):
        b = p.read_bytes()
        self.send_response(200)
        self.send_header("Content-Type", (mimetypes.guess_type(str(p))[0] or "application/octet-stream")
                         + ("; charset=utf-8" if p.suffix == ".html" else ""))
        self.send_header("Content-Length", str(len(b)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(b)

    def events(self):
        self.send_response(200)
        self.send_header("Content-Type", "text/event-stream; charset=utf-8")
        self.send_header("Cache-Control", "no-cache")
        self.end_headers()
        q, backlog = self.app.hub.subscribe()
        try:
            for item in backlog[-1500:]:
                self.wfile.write(("data: " + json.dumps(item, ensure_ascii=False) + "\n\n").encode("utf-8"))
            self.wfile.flush()
            while True:
                try:
                    item = q.get(timeout=15)
                    chunk = "data: " + json.dumps(item, ensure_ascii=False) + "\n\n"
                except queue.Empty:
                    chunk = ": ping\n\n"
                self.wfile.write(chunk.encode("utf-8"))
                self.wfile.flush()
        except (BrokenPipeError, ConnectionResetError, ConnectionAbortedError, OSError):
            pass
        finally:
            self.app.hub.unsubscribe(q)


def serve(root, port=25600, open_browser=True, register=True):
    app = App(root)
    Handler.app = app
    httpd = ThreadingHTTPServer(("127.0.0.1", port), Handler)
    httpd.daemon_threads = True
    url = f"http://127.0.0.1:{port}/"
    # 让命令行 / MCP 能找到 UI 并上报操作
    info = root / ".devloop" / "ui.json"
    if register:
        info.parent.mkdir(exist_ok=True)
        info.write_text(json.dumps({"port": port}), encoding="utf-8")

    for fn in (app.status_loop, app.game_stream_loop, app.watch_loop):
        threading.Thread(target=fn, daemon=True).start()
    app.hub.activity("Jinkra MC DevLoop 控制台已启动", level="success")
    print(f"Jinkra MC DevLoop 控制台: {url}  （关闭此窗口即退出）", flush=True)
    if open_browser:
        threading.Timer(0.8, lambda: webbrowser.open(url)).start()
    try:
        httpd.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        try:
            if register:
                info.unlink()
        except OSError:
            pass


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--project", default=str(HERE.parent))
    ap.add_argument("--port", type=int, default=25600)
    ap.add_argument("--no-open", action="store_true")
    ap.add_argument("--no-register", action="store_true", help="不写 .devloop/ui.json（调试用的第二个实例）")
    a = ap.parse_args()
    serve(dl.find_project(a.project), a.port, not a.no_open, not a.no_register)


if __name__ == "__main__":
    if hasattr(sys.stdout, "reconfigure"):
        sys.stdout.reconfigure(encoding="utf-8")
    main()
