#!/usr/bin/env python3
"""Jinkra MC DevLoop 命令行：编译 → 热重载 → 测试 → 实时状态，供人和 Agent 共用。

不带子命令时打开图形控制台。示例：
  python tools/devloop.py setup                 # 检查环境，缺少 JDK 21 时自动安装
  python tools/devloop.py init <项目目录>        # 接入已有的模组 / 插件，不改它的 build.gradle
  python tools/devloop.py status
  python tools/devloop.py reload                # 增量编译 + 热替换 + 按需重载资源/数据
  python tools/devloop.py cmd "give @s diamond"  # 在游戏里执行命令并返回输出
  python tools/devloop.py logs -f --grep ERROR
  python tools/devloop.py watch                  # 实时事件流
  python tools/devloop.py test                   # 无界面 GameTest，返回逐项结果
  python tools/devloop.py start client           # 后台启动游戏（自动进入测试世界）
所有子命令都支持 --json，输出机器可读结果。
"""
import argparse
import base64
import json
import os
import re
import subprocess
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
import xml.etree.ElementTree as ET
from pathlib import Path

IS_WIN = os.name == "nt"
HOME = Path(__file__).resolve().parent.parent


# ----------------------------------------------------------------------------- 项目与会话

def find_project(start):
    p = Path(start).resolve()
    for d in [p, *p.parents]:
        if (d / "devloop.json").exists():
            return d
    for d in [p, *p.parents]:
        if (d / "gradlew").exists():
            return d
    raise SystemExit("找不到项目根目录（需要 devloop.json 或 gradlew）")


def load_raw_config(root):
    f = root / "devloop.json"
    return json.loads(f.read_text(encoding="utf-8")) if f.exists() else {}


def list_targets(root):
    raw = load_raw_config(root)
    return list(raw.get("targets", {}).keys()) or ["default"], raw.get("default")


def load_config(root, target=None):
    """读取 devloop.json。多平台格式：{"default": "...", "targets": {名称: {dir, module, runDirs, test}}}。"""
    raw = load_raw_config(root)
    if "targets" in raw:
        name = target or os.environ.get("DEVLOOP_TARGET") or raw.get("default") or next(iter(raw["targets"]))
        if name not in raw["targets"]:
            raise SystemExit(f"未知平台 {name!r}，可选：{', '.join(raw['targets'])}")
        cfg = {k: v for k, v in raw.items() if k not in ("targets", "default")}
        cfg.update(raw["targets"][name])
        cfg["target"] = name
    else:  # 旧的单平台格式
        cfg = dict(raw)
        cfg["target"] = "default"
        cfg.setdefault("test", {"task": "runGametest", "report": cfg.get("gametestReport", "build/gametest/junit.xml")})
    cfg.setdefault("dir", ".")
    cfg.setdefault("module", "")
    cfg.setdefault("runDirs", {"client": "run", "server": "run-server"})
    cfg.setdefault("test", {})
    return cfg


def properties(path):
    out = {}
    if path.exists():
        for line in path.read_text(encoding="utf-8", errors="replace").splitlines():
            if "=" in line and not line.lstrip().startswith("#"):
                key, value = line.split("=", 1)
                out[key.strip()] = value.strip()
    return out


def build_dir(root, cfg):
    return (root / cfg["dir"]).resolve()


def module_dir(root, cfg):
    b = build_dir(root, cfg)
    return b / cfg["module"] if cfg["module"] else b


def gradle_task(cfg, name):
    return f":{cfg['module']}:{name}" if cfg["module"] else name


def project_args(root, cfg):
    """各平台是独立的 Gradle 构建，共用根目录的 gradlew，用 -p 指定。"""
    return [] if cfg["dir"] in (".", "") else ["-p", str(build_dir(root, cfg))]


def session_files(root, cfg):
    out = []
    for side, rd in cfg["runDirs"].items():
        f = module_dir(root, cfg) / rd / ".devloop" / "session.json"
        if f.exists():
            out.append((f.stat().st_mtime, side, f))
    out.sort(reverse=True)
    return out


def load_session(root, cfg, side=None):
    for _, s, f in session_files(root, cfg):
        if side and s != side:
            continue
        try:
            data = json.loads(f.read_text(encoding="utf-8"))
            data["side"] = s
            return data
        except Exception:
            continue
    return None


class NotRunning(Exception):
    pass


def api(session, method, path, body=None, timeout=300):
    if not session:
        raise NotRunning("游戏未运行（找不到会话文件）。先执行 start client 或 start server")
    url = f"http://127.0.0.1:{session['port']}{path}"
    data = json.dumps(body or {}).encode("utf-8") if method == "POST" else None
    req = urllib.request.Request(url, data=data, method=method,
                                 headers={"X-DevLoop-Token": session["token"], "Content-Type": "application/json"})
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            return json.loads(r.read().decode("utf-8"))
    except urllib.error.HTTPError as e:
        try:
            return json.loads(e.read().decode("utf-8"))
        except Exception:
            return {"ok": False, "error": f"HTTP {e.code}"}
    except (urllib.error.URLError, ConnectionError, TimeoutError) as e:
        raise NotRunning(f"无法连接游戏控制接口（游戏可能已退出）: {e}")


# ----------------------------------------------------------------------------- Gradle

def gradle_cmd(root):
    script = root / ("gradlew.bat" if IS_WIN else "gradlew")
    if not script.exists():  # 项目没有自带 Gradle 时用 DevLoop 的
        script = HOME / script.name
        return ([str(script)] if IS_WIN else ["sh", str(script)]) + ["-p", str(root)]
    return [str(script)] if IS_WIN else ["sh", str(script)]


COMPILE_ERR = re.compile(r"^(?P<file>.+?\.(?:java|kt)):(?P<line>\d+): (?:error|错误): (?P<msg>.+)$")
KOTLIN_ERR = re.compile(r"^e: (?:file:///)?(?P<file>.+?\.kt):(?P<line>\d+):\d+ (?P<msg>.+)$")


def java_major(home):
    rel = Path(home) / "release"
    try:
        m = re.search(r'JAVA_VERSION="(\d+)', rel.read_text(encoding="utf-8", errors="replace"))
        return int(m.group(1)) if m else 0
    except OSError:
        return 0


def jdk_version(cfg):
    return int(cfg.get("jdk") or 21)


def find_jdk(cfg):
    """查找运行 Gradle 的 JDK：优先 devloop.json 的 javaHome，其次 JAVA_HOME，再搜索常见安装位置。

    默认只认 21：构建脚本要求 21，更新的版本又可能不被项目的 Gradle 支持。
    个别项目需要更高版本，由 devloop.json 的 jdk 指定（init 会自动写入）。
    """
    wanted = jdk_version(cfg)
    cands = [cfg.get("javaHome"), os.environ.get("JAVA_HOME")]
    bases = []
    if IS_WIN:
        for env in ("ProgramFiles", "ProgramW6432"):
            pf = os.environ.get(env)
            if pf:
                bases += [Path(pf) / d for d in ("Eclipse Adoptium", "Java", "Microsoft", "Zulu", "BellSoft", "Amazon Corretto")]
    else:
        bases += [Path("/usr/lib/jvm"), Path("/opt")]
        mac = Path("/Library/Java/JavaVirtualMachines")
        if mac.is_dir():
            cands += [str(d / "Contents" / "Home") for d in mac.iterdir()]
    bases.append(Path.home() / ".jdks")
    for b in bases:
        if b.is_dir():
            for d in sorted((d for d in b.iterdir() if d.is_dir()), reverse=True):
                cands += [str(d), str(d / "Contents" / "Home")]
    for c in cands:
        if c and java_major(c) == wanted and any((Path(c) / "bin" / n).exists() for n in ("javac", "javac.exe")):
            return c
    return None


def gradle_env(cfg):
    env = dict(os.environ)
    jdk = find_jdk(cfg)
    if jdk:
        env["JAVA_HOME"] = jdk
    return env


def proxy_args(cfg):
    """Gradle 默认不走系统代理：读取 devloop.json 的 proxy 或 Windows 系统代理，转成 -D 参数。"""
    proxy = (cfg or {}).get("proxy")
    if proxy is None and IS_WIN:
        try:
            import winreg
            k = winreg.OpenKey(winreg.HKEY_CURRENT_USER, r"Software\Microsoft\Windows\CurrentVersion\Internet Settings")
            if winreg.QueryValueEx(k, "ProxyEnable")[0]:
                proxy = winreg.QueryValueEx(k, "ProxyServer")[0]
        except OSError:
            proxy = None
    if not proxy:
        return []
    if "=" in proxy:  # 形如 http=host:port;https=host:port
        parts = dict(p.split("=", 1) for p in proxy.split(";") if "=" in p)
        proxy = parts.get("https") or parts.get("http") or next(iter(parts.values()))
    proxy = proxy.split("://")[-1]
    host, _, port = proxy.rpartition(":")
    if not host or not port.isdigit():
        return []
    args = []
    for scheme in ("http", "https"):
        # 不设 nonProxyHosts：其中的 | 会被 gradlew.bat 当作管道符；Java 默认本机地址不走代理
        args += [f"-D{scheme}.proxyHost={host}", f"-D{scheme}.proxyPort={port}"]
    return args


def inject_args(cfg):
    if not cfg.get("inject"):
        return []
    import devloop_setup
    return devloop_setup.inject_args(cfg)


def prepare(cfg):
    """启动、重载和测试前的检查，有问题时返回给用户的说明。"""
    if not find_jdk(cfg):
        return {"ok": False, "error": f"没有找到 JDK {jdk_version(cfg)}。先执行 setup，会自动下载安装"}
    if cfg.get("inject"):
        import devloop_setup
        output = devloop_setup.build_jars(cfg["inject"], force=False)
        if output:
            return {"ok": False, "error": "DevLoop 适配文件构建失败", "output": output}
    return None


def kill_tree(p):
    """结束 Gradle 客户端；它断开后守护进程会取消构建并关掉游戏。"""
    if IS_WIN:
        subprocess.run(["taskkill", "/T", "/F", "/PID", str(p.pid)], capture_output=True)
    else:
        p.terminate()


def run_gradle(root, tasks, extra=None, cfg=None, quiet=True, stop_on=None):
    cfg = cfg or {"dir": "."}
    cmd = gradle_cmd(root) + project_args(root, cfg) + tasks + ["--console=plain"] + (["-q"] if quiet else []) \
        + proxy_args(cfg) + inject_args(cfg) + (extra or [])
    t0 = time.time()
    p = subprocess.Popen(cmd, cwd=root, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, stdin=subprocess.DEVNULL,
                         text=True, encoding="utf-8", errors="replace", env=gradle_env(cfg or {}))
    captured = []
    for line in p.stdout:
        captured.append(line)
        if stop_on and stop_on in line:
            kill_tree(p)
            break
    p.stdout.close()
    p.wait()
    out = "".join(captured)
    errors = []
    for line in out.splitlines():
        m = COMPILE_ERR.match(line.strip()) or KOTLIN_ERR.match(line.strip())
        if m:
            e = {"file": m.group("file"), "line": int(m.group("line")), "message": m.group("msg")}
            if e not in errors:
                errors.append(e)
    lines = [l for l in out.splitlines() if l.strip()]
    return {"ok": p.returncode == 0, "millis": int((time.time() - t0) * 1000), "errors": errors,
            "output": lines[-40:] if p.returncode != 0 else [], "_all": lines}


# ----------------------------------------------------------------------------- 子命令

def cmd_status(a, root, cfg):
    s = load_session(root, cfg, a.side)
    if not s:
        return {"ok": True, "running": False, "message": "游戏未运行"}
    try:
        st = api(s, "GET", "/status", timeout=10)
    except NotRunning as e:
        return {"ok": True, "running": False, "message": str(e)}
    st["running"] = True
    st["side"] = s["side"]
    return st


def cmd_reload(a, root, cfg):
    result = {"ok": True}
    if not a.no_build:
        problem = prepare(cfg)
        if problem:
            return problem
        b = run_gradle(root, [gradle_task(cfg, "devloopBuild")], cfg=cfg)
        b.pop("_all", None)
        result["build"] = b
        if not b["ok"]:
            result["ok"] = False
            result["stage"] = "build"
            return result
    s = load_session(root, cfg, a.side)
    body = {"classes": a.classes, "resources": a.resources, "data": a.data}
    r = api(s, "POST", "/reload", body)
    result["reload"] = r
    result["ok"] = bool(r.get("ok"))
    result["needsRestart"] = bool(r.get("needsRestart"))
    return result


def cmd_cmd(a, root, cfg):
    s = load_session(root, cfg, a.side)
    body = {"command": a.command, "waitMs": a.wait}
    if a.as_:
        body["as"] = a.as_
    return api(s, "POST", "/command", body)


def cmd_logs(a, root, cfg):
    s = load_session(root, cfg, a.side)
    since = a.since
    if since is None:
        st = api(s, "GET", "/status", timeout=10)
        since = int(st.get("lastSeq", 0)) if a.wait_for else max(0, int(st.get("lastSeq", 0)) - a.tail)
    q = {"since": since, "limit": 2000}
    if a.grep:
        q["grep"] = a.grep
    if a.wait_for:
        # 等待某条日志出现（Agent 用来确认异步行为），超时返回 ok=false
        pat = re.compile(a.wait_for)
        q.pop("grep", None)
        deadline = time.time() + a.timeout
        while time.time() < deadline:
            r = api(s, "GET", "/logs?" + urllib.parse.urlencode(q), timeout=30)
            for it in r.get("items", []):
                if pat.search(str(it.get("line", it.get("data", "")))) or pat.search(str(it.get("event", ""))):
                    return {"ok": True, "matched": it}
            q["since"] = r.get("next", q["since"])
            time.sleep(0.3)
        return {"ok": False, "error": f"{a.timeout}s 内未出现匹配 {a.wait_for!r} 的日志"}
    if not a.follow:
        r = api(s, "GET", "/logs?" + urllib.parse.urlencode(q), timeout=30)
        return r
    while True:
        r = api(s, "GET", "/logs?" + urllib.parse.urlencode(q), timeout=30)
        for it in r.get("items", []):
            print_entry(it, a.json)
        q["since"] = r.get("next", q["since"])
        time.sleep(0.5)


def print_entry(it, as_json):
    if as_json:
        print(json.dumps(it, ensure_ascii=False), flush=True)
    elif it.get("type") == "log":
        print(it.get("line", ""), flush=True)
    else:
        ts = time.strftime("%H:%M:%S", time.localtime(it.get("time", 0) / 1000))
        print(f"[{ts}] ★ {it.get('event')} {json.dumps(it.get('data'), ensure_ascii=False)}", flush=True)


def cmd_watch(a, root, cfg):
    s = load_session(root, cfg, a.side)
    if not s:
        raise NotRunning("游戏未运行")
    url = f"http://127.0.0.1:{s['port']}/events?logs={'1' if a.logs else '0'}"
    req = urllib.request.Request(url, headers={"X-DevLoop-Token": s["token"]})
    with urllib.request.urlopen(req, timeout=None) as r:
        for raw in r:
            line = raw.decode("utf-8").rstrip("\n")
            if line.startswith("data: "):
                print_entry(json.loads(line[6:]), a.json)


GT_FAILED = re.compile(r"\]: (?:Test )?(?P<name>[\w.:/-]+) failed!? ?(?P<msg>.*)$")
# 没有测试时 Minecraft 抛出的错误；Forge 之后不会自己退出
NO_TESTS = "No test functions were given"
GT_TOTAL = re.compile(r"(\d+) GAME TESTS COMPLETE")
GT_ALL_PASSED = re.compile(r"All (\d+) required tests passed")
GT_SOME_FAILED = re.compile(r"(\d+) required tests failed")


def parse_junit(files):
    tests = []
    for f in files:
        for tc in ET.parse(f).getroot().iter("testcase"):
            item = {"name": tc.get("name"), "suite": tc.get("classname"), "time": float(tc.get("time") or 0)}
            fail = tc.find("failure") if tc.find("failure") is not None else tc.find("error")
            item["passed"] = fail is None
            if fail is not None:
                item["message"] = (fail.get("message") or fail.text or "").strip()[:2000]
            tests.append(item)
    return tests


def parse_gametest_log(lines):
    """没有 JUnit 报告时（NeoForge / Forge 的 GameTest 服务器）从日志里提取结果。"""
    total = None
    failed = []
    for l in lines:
        m = GT_TOTAL.search(l) or GT_ALL_PASSED.search(l)
        if m:
            total = int(m.group(1))
        m = GT_FAILED.search(l)
        if m and "required tests failed" not in l:
            failed.append({"name": m.group("name"), "passed": False, "message": m.group("msg").strip()})
    if total is None:
        return None
    tests = list(failed)
    for i in range(max(0, total - len(failed))):
        tests.append({"name": f"（通过的测试 #{i + 1}）", "passed": True})
    return tests


def cmd_test(a, root, cfg):
    t = cfg.get("test") or {}
    if not t.get("task"):
        return {"ok": False, "error": f"平台 {cfg['target']} 未配置测试任务"}
    problem = prepare(cfg)
    if problem:
        return problem
    mdir = module_dir(root, cfg)
    report = mdir / t["report"] if t.get("report") else None
    junit_dir = mdir / t["junitDir"] if t.get("junitDir") else None
    if report and report.exists():
        report.unlink()
    if junit_dir and junit_dir.is_dir():
        for f in junit_dir.glob("*.xml"):
            f.unlink()
    b = run_gradle(root, [gradle_task(cfg, t["task"])], cfg=cfg, quiet=False, stop_on=NO_TESTS)
    lines = b.pop("_all", [])
    result = {"ok": b["ok"], "build": {k: b[k] for k in ("ok", "millis", "errors")}}
    tests = None
    if report and report.exists():
        tests = parse_junit([report])
    elif junit_dir and junit_dir.is_dir() and any(junit_dir.glob("*.xml")):
        tests = parse_junit(sorted(junit_dir.glob("*.xml")))
    else:
        tests = parse_gametest_log(lines)
    if tests is None:
        result["ok"] = False
        if b["ok"] or any(NO_TESTS in l for l in lines):
            result["error"] = "项目里还没有测试"
            return result
        result["error"] = "未得到测试结果（可能编译失败或测试服务器启动失败）"
        result["output"] = lines[-40:]
        return result
    failed = [x for x in tests if not x["passed"]]
    result.update({"ok": not failed, "total": len(tests), "passed": len(tests) - len(failed),
                   "failed": len(failed), "tests": tests})
    if failed and not b["ok"]:
        result["output"] = lines[-20:]
    return result


def cmd_targets(a, root, cfg):
    names, default = list_targets(root)
    raw = load_raw_config(root).get("targets", {})
    return {"ok": True, "default": default, "current": cfg["target"],
            "targets": [{"name": n, "sides": list((raw.get(n) or {}).get("runDirs", {}).keys()),
                         "dir": (raw.get(n) or {}).get("dir", ".")} for n in names]}


def eula_marker(root):
    return root / ".devloop" / "eula-accepted"


def cmd_accept_eula(a, root, cfg):
    """记录用户已同意 Minecraft EULA（仅本机，已被 gitignore）。之后启动开发服务端会自动写入 eula=true。"""
    m = eula_marker(root)
    m.parent.mkdir(parents=True, exist_ok=True)
    m.write_text(f"accepted {time.strftime('%Y-%m-%d %H:%M:%S')}\nhttps://aka.ms/MinecraftEULA\n", encoding="utf-8")
    return {"ok": True, "message": "已记录同意 Minecraft EULA（仅本机）"}


def cmd_setup(a, root, cfg):
    import devloop_setup
    return devloop_setup.setup(root, cfg)


def cmd_ui(a, root, cfg):
    import devloop_setup
    import devloop_ui
    devloop_setup.ensure_jdk(cfg, ask=True)
    port = getattr(a, "port", 25600)
    try:
        devloop_ui.serve(root, port, open_browser=not getattr(a, "no_open", False))
    except OSError as e:
        return {"ok": False, "error": f"端口 {port} 无法使用，控制台可能已经打开：http://127.0.0.1:{port}/（{e}）"}


def cmd_screenshot(a, root, cfg):
    return api(load_session(root, cfg, "client"), "POST", "/screenshot")


def cmd_stop(a, root, cfg):
    return api(load_session(root, cfg, a.side), "POST", "/stop", timeout=15)


class _WmiProc:
    """WMI 创建的进程：只能查询是否仍在运行。"""

    def __init__(self, pid):
        self.pid = pid
        self.returncode = None

    def poll(self):
        """用 Windows API 查询进程是否仍在运行（比 tasklist 可靠）。"""
        import ctypes
        k32 = ctypes.windll.kernel32
        h = k32.OpenProcess(0x1000, False, self.pid)  # PROCESS_QUERY_LIMITED_INFORMATION
        if not h:
            self.returncode = -1
            return -1
        try:
            code = ctypes.c_ulong()
            if not k32.GetExitCodeProcess(h, ctypes.byref(code)):
                return None  # 查询失败时不判定为退出
            if code.value == 259:  # STILL_ACTIVE
                return None
            self.returncode = code.value
            return code.value
        finally:
            k32.CloseHandle(h)


def launch_detached(cmd, root, log, env):
    """后台启动游戏，且不随当前终端 / SSH 会话一起结束。"""
    if IS_WIN:
        # 经 WMI 创建的进程不属于当前会话的作业对象，SSH 断开后不会被系统一并结束
        line = subprocess.list2cmdline(cmd)
        java_home = env.get("JAVA_HOME", "")
        inner = (f'set "JAVA_HOME={java_home}" && ' if java_home else "") + f'{line} > "{log}" 2>&1'
        ps = ("$r = Invoke-CimMethod -ClassName Win32_Process -MethodName Create -Arguments @{"
              f"CommandLine='cmd.exe /d /c \"{inner.replace(chr(39), chr(39) * 2)}\"'; "
              f"CurrentDirectory='{str(root).replace(chr(39), chr(39) * 2)}'}}; "
              "if ($r.ReturnValue -eq 0) { $r.ProcessId } else { 'ERR' + $r.ReturnValue }")
        p = subprocess.run(["powershell", "-NoProfile", "-Command", ps], capture_output=True, text=True,
                           encoding="utf-8", errors="replace")
        out = (p.stdout or "").strip().splitlines()
        if out and out[-1].strip().isdigit():
            return _WmiProc(int(out[-1].strip()))
        # WMI 不可用时退回普通方式
        logf = open(log, "w", encoding="utf-8")
        return subprocess.Popen(cmd, cwd=root, stdout=logf, stderr=subprocess.STDOUT, stdin=subprocess.DEVNULL,
                                env=env, creationflags=0x00000008 | 0x00000200)
    logf = open(log, "w", encoding="utf-8")
    return subprocess.Popen(cmd, cwd=root, stdout=logf, stderr=subprocess.STDOUT, stdin=subprocess.DEVNULL,
                            env=env, start_new_session=True)


def cmd_start(a, root, cfg):
    side = a.target
    problem = prepare(cfg)
    if problem:
        return problem
    existing = load_session(root, cfg, side)
    if existing:
        try:
            api(existing, "GET", "/status", timeout=5)
            return {"ok": True, "alreadyRunning": True, "side": side, "port": existing["port"]}
        except NotRunning:
            pass
    if side not in cfg["runDirs"]:
        return {"ok": False, "error": f"平台 {cfg['target']} 不支持启动{'客户端' if side == 'client' else '服务端'}"}
    run_dir = module_dir(root, cfg) / cfg["runDirs"][side]
    if side == "server":
        eula = run_dir / "eula.txt"
        if not (eula.exists() and "eula=true" in eula.read_text(encoding="utf-8", errors="replace")):
            if not eula_marker(root).exists():
                return {"ok": False, "needsEula": True,
                        "error": "启动服务端前需要同意 Minecraft EULA（https://aka.ms/MinecraftEULA）。"
                                 "同意后执行 accept-eula，再重新启动"}
            run_dir.mkdir(parents=True, exist_ok=True)
            eula.write_text("# 由 Jinkra MC DevLoop 按用户的同意写入\neula=true\n", encoding="utf-8")
    (run_dir / ".devloop").mkdir(parents=True, exist_ok=True)
    sess = run_dir / ".devloop" / "session.json"
    if sess.exists():
        sess.unlink()
    log = run_dir / ".devloop" / "launch.log"
    task = gradle_task(cfg, "runClient" if side == "client" else "runServer")
    cmd = gradle_cmd(root) + project_args(root, cfg) + [task, "--console=plain"] + proxy_args(cfg) + inject_args(cfg)
    if side == "client" and not getattr(a, "foreground", False):
        cmd.append("-Pdevloop.background=true")  # 窗口不抢焦点、不锁鼠标
    proc = launch_detached(cmd, root, log, gradle_env(cfg))
    result = {"ok": True, "side": side, "pid": proc.pid, "log": str(log)}
    if not a.wait:
        return result
    print(f"正在启动，首次需要下载游戏和依赖，请耐心等待。日志：{log}", file=sys.stderr, flush=True)
    deadline = time.time() + a.timeout
    while time.time() < deadline:
        if proc.poll() is not None:
            result.update(ok=False, error=f"启动进程已退出（代码 {proc.returncode}），见日志 {log}",
                          output=log.read_text(encoding="utf-8", errors="replace").splitlines()[-30:])
            return result
        s = load_session(root, cfg, side)
        if s:
            try:
                st = api(s, "GET", "/status", timeout=5)
                game = st.get("game", {})
                if side == "server":
                    ready = game.get("state") == "running"
                elif a.until_world:
                    ready = bool((game.get("client") or {}).get("inWorld")) and game.get("state") == "running"
                else:
                    ready = "loader" in game
                if ready:
                    result["status"] = st
                    return result
            except NotRunning:
                pass
        time.sleep(2)
    result.update(ok=False, error=f"等待超时（{a.timeout}s），游戏可能仍在启动，见日志 {log}")
    return result


# ----------------------------------------------------------------------------- 输出

def human(name, r):
    if name == "reload":
        b = r.get("build")
        if b:
            print(f"编译: {'成功' if b['ok'] else '失败'} ({b['millis']}ms)")
            for e in b.get("errors", []):
                print(f"  ✗ {e['file']}:{e['line']} {e['message']}")
            if not b["ok"] and not b.get("errors"):
                print("\n".join("  " + l for l in b.get("output", [])))
        rl = r.get("reload")
        if rl:
            c = rl.get("classes", {})
            print(f"热替换: {len(c.get('redefined', []))} 个类" + (f"，新增 {len(c['added'])}" if c.get("added") else "")
                  + f"（增强模式={'开' if c.get('enhancedRedefinition') else '关'}）")
            for f in c.get("failed", []):
                print(f"  ✗ {f['class']}: {f['reason']}")
            if rl.get("changedResources"):
                print(f"资源变化: {len(rl['changedResources'])} 个文件")
            for k, label in (("resources", "资源重载"), ("data", "数据重载")):
                v = rl.get(k, {})
                if not v.get("skipped"):
                    print(f"{label}: {'成功' if v.get('ok') else '失败 ' + str(v.get('error'))}" + (f" ({v.get('millis')}ms)" if v.get('millis') else ""))
            if rl.get("needsRestart"):
                print("⚠ 部分修改无法热替换，需要重启游戏")
            if rl.get("error"):
                print("错误:", rl["error"])
        if r.get("error"):
            print("✗", r["error"])
            for l in r.get("output") or []:
                print("  " + l)
        else:
            print("结果:", "✔ 成功" if r.get("ok") else "✗ 失败")
    elif name == "test" and "tests" in r:
        for t in r["tests"]:
            print(("  ✔ " if t["passed"] else "  ✗ ") + t["name"] + ("" if t["passed"] else f" — {t.get('message', '')}"))
        print(f"共 {r['total']} 项，通过 {r['passed']}，失败 {r['failed']}")
    elif name == "cmd":
        for l in r.get("output", []):
            print(l)
        if not r.get("ok"):
            print("错误:", r.get("error"))
        else:
            print(f"(success={r.get('success')}, result={r.get('result')})")
    elif name == "setup":
        if r.get("ok"):
            print(f"✔ Python {r['python']}")
            print(f"✔ JDK {r['jdkVersion']}{'（刚刚安装）' if r['jdkInstalled'] else ''}：{r['jdk']}")
            print(f"✔ Agent 配置{'已生成' if r['mcpCreated'] else '已存在，没有改动'}：{r['mcp']}")
            print("环境已就绪。")
        else:
            print("✗", r.get("error"))
    elif name == "init" and r.get("ok"):
        print(f"✔ 已接入 {r['project']}")
        print(f"  平台：{'、'.join(r['targets'])}")
        print(f"  新增文件：{'、'.join(r['created'])}（没有修改原有文件）")
        run = ".\\DevLoop" if IS_WIN else "./devloop.sh"
        print(f"接下来进入该目录执行 {run} 打开控制台，或执行 {run} start {r['side']}")
    elif name == "start" and r.get("ok"):
        print("游戏已经在运行。" if r.get("alreadyRunning") else "✔ 已启动" if "status" in r else "正在启动，日志：" + r["log"])
    elif name == "accept-eula":
        print("✔", r["message"])
    elif name == "stop" and r.get("ok"):
        print("✔ 正在关闭游戏")
    elif not r.get("ok", True) and r.get("error"):
        print("✗", r["error"])
        for l in r.get("output") or []:
            print("  " + l)
    elif name == "logs":
        for it in r.get("items", []):
            print_entry(it, False)
    else:
        print(json.dumps(r, ensure_ascii=False, indent=2))


# ----------------------------------------------------------------------------- 向图形控制台上报

REPORTED = {"reload", "cmd", "test", "start", "stop", "screenshot"}


def ui_report(root, text, level="info", detail=None):
    """控制台（devloop_ui.py）在运行时，把命令行 / Agent 的操作显示到它的「动态」里。"""
    f = root / ".devloop" / "ui.json"
    if not f.exists():
        return
    try:
        port = json.loads(f.read_text(encoding="utf-8"))["port"]
        body = {"text": text, "level": level, "source": os.environ.get("DEVLOOP_SOURCE", "cli"), "detail": detail}
        req = urllib.request.Request(f"http://127.0.0.1:{port}/api/activity", data=json.dumps(body).encode("utf-8"),
                                     headers={"Content-Type": "application/json"}, method="POST")
        urllib.request.urlopen(req, timeout=1).read()
    except Exception:
        pass


def describe_start(a):
    return {"reload": "开始编译并重载", "cmd": f"执行命令 /{getattr(a, 'command', '')}", "test": "运行 GameTest",
            "start": f"启动{'客户端' if getattr(a, 'target', '') == 'client' else '服务端'}",
            "stop": "关闭游戏", "screenshot": "截图"}[a.name]


def describe_end(a, r):
    ok = r.get("ok", True)
    if a.name == "reload":
        b = r.get("build") or {}
        if b and not b.get("ok"):
            return f"编译失败：{len(b.get('errors', []))} 个错误", "error", b.get("errors")
        c = (r.get("reload") or {}).get("classes") or {}
        if r.get("needsRestart"):
            return "重载完成，但有修改需要重启", "warn", c.get("failed")
        return (f"重载完成：替换 {len(c.get('redefined', []))} 个类", "success", None) if ok else \
            (f"重载失败：{r.get('error') or (r.get('reload') or {}).get('error')}", "error", None)
    if a.name == "cmd":
        out = "；".join(r.get("output", [])[:3])
        return (f"/{a.command} → {out or '（无输出）'}", "success" if r.get("success") else "warn", None) if ok else \
            (f"/{a.command} 失败：{r.get('error')}", "error", None)
    if a.name == "test" and "total" in r:
        return f"GameTest：{r['passed']}/{r['total']} 通过", "success" if ok else "error", None
    return ("完成：" + describe_start(a), "success", None) if ok else (f"{describe_start(a)}失败：{r.get('error')}", "error", None)


def main(argv=None):
    argv = list(sys.argv[1:] if argv is None else argv)
    if "--args-b64" in argv:  # 远程调用：参数整体经 base64 传入，避免 SSH/PowerShell 转义问题
        i = argv.index("--args-b64")
        return main(json.loads(base64.b64decode(argv[i + 1]).decode("utf-8")))
    ap = argparse.ArgumentParser(prog="devloop", description="Jinkra MC DevLoop：模组/插件热重载与自动化测试")
    ap.add_argument("--project", default=os.getcwd(), help="项目目录（默认当前目录向上查找 devloop.json）")
    ap.add_argument("--json", action="store_true", help="输出 JSON")
    ap.add_argument("--side", choices=["client", "server"], help="有多个实例时指定连接哪个")
    ap.add_argument("--target", dest="platform", help="平台：fabric / neoforge / forge / paper（默认见 devloop.json）")
    ap.add_argument("--args-b64", help=argparse.SUPPRESS)  # 远程调用时用 base64 传参，避免 shell 转义问题
    sub = ap.add_subparsers(dest="name")

    p = sub.add_parser("ui", help="打开图形控制台（不带子命令时的默认动作）")
    p.add_argument("--port", type=int, default=25600)
    p.add_argument("--no-open", action="store_true", help="不自动打开浏览器")
    sub.add_parser("setup", help="检查环境，缺少 JDK 时自动安装，并生成 Agent 用的 .mcp.json")
    p = sub.add_parser("init", help="接入已有的模组 / 插件项目，不修改它的 build.gradle")
    p.add_argument("path", help="项目目录")

    sub.add_parser("status", help="查看游戏与探针状态")

    p = sub.add_parser("reload", help="增量编译并热重载")
    p.add_argument("--no-build", action="store_true", help="跳过编译（例如 IDE 已经编译过）")
    for k in ("classes", "resources", "data"):
        p.add_argument(f"--{k}", default="auto" if k != "classes" else "true", choices=["true", "false", "auto"])

    p = sub.add_parser("cmd", help="在游戏中执行命令")
    p.add_argument("command")
    p.add_argument("--as", dest="as_", help="执行者：server 或玩家名（默认单人时用该玩家）")
    p.add_argument("--wait", type=int, default=0, help="执行后继续收集输出的毫秒数（异步命令用）")

    p = sub.add_parser("logs", help="查看游戏日志")
    p.add_argument("--since", type=int)
    p.add_argument("--tail", type=int, default=100)
    p.add_argument("--grep")
    p.add_argument("-f", "--follow", action="store_true")
    p.add_argument("--wait-for", help="等待匹配该正则的日志/事件出现（从当前位置开始）")
    p.add_argument("--timeout", type=int, default=60)

    p = sub.add_parser("watch", help="实时事件流（Ctrl+C 退出）")
    p.add_argument("--logs", action="store_true", help="同时输出日志")

    sub.add_parser("test", help="运行无界面 GameTest 并返回结果")
    sub.add_parser("screenshot", help="客户端截图")
    sub.add_parser("stop", help="关闭游戏")
    sub.add_parser("targets", help="列出可用平台")
    sub.add_parser("accept-eula", help="记录你已同意 Minecraft EULA（启动开发服务端需要）")

    p = sub.add_parser("start", help="后台启动游戏")
    p.add_argument("target", choices=["client", "server"])
    p.add_argument("--no-wait", dest="wait", action="store_false")
    p.add_argument("--until-world", action="store_true", help="客户端等到进入世界再返回")
    p.add_argument("--foreground", action="store_true", help="前台启动（允许游戏窗口获取焦点、锁定鼠标）")
    p.add_argument("--timeout", type=int, default=600)

    a = ap.parse_args(argv)

    if a.name == "init":
        import devloop_setup
        r = devloop_setup.init(a.path)
        if r["ok"]:
            r["side"] = "server" if r["targets"][0].startswith("paper") else "client"
        print(json.dumps(r, ensure_ascii=False)) if a.json else human("init", r)
        return 0 if r["ok"] else 1
    a.name = a.name or "ui"

    root = find_project(a.project)
    cfg = load_config(root, a.platform)
    fn = globals()["cmd_" + a.name.replace("-", "_")]
    report = a.name in REPORTED
    if report:
        ui_report(root, describe_start(a))
    try:
        r = fn(a, root, cfg)
        if report and r is not None:
            ui_report(root, *describe_end(a, r))
    except NotRunning as e:
        r = {"ok": False, "running": False, "error": str(e)}
        if report:
            ui_report(root, f"{describe_start(a)}失败：游戏未运行", "error")
    except KeyboardInterrupt:
        return 130
    except (RuntimeError, OSError) as e:
        r = {"ok": False, "error": str(e)}
    if r is None:
        return 0
    if a.json:
        print(json.dumps(r, ensure_ascii=False))
    else:
        human(a.name, r)
    return 0 if r.get("ok", True) else 1


if __name__ == "__main__":
    for stream in (sys.stdout, sys.stderr):
        if hasattr(stream, "reconfigure"):
            stream.reconfigure(encoding="utf-8")
    sys.exit(main())
