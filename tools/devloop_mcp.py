#!/usr/bin/env python3
"""Jinkra MC DevLoop 的 MCP Server（stdio，零依赖）。

让 Claude Code 等 Agent 直接调用：编译+热重载、执行游戏命令、读日志、跑 GameTest、截图、查状态。

本机模式（游戏与 Agent 在同一台机器）：
    python tools/devloop_mcp.py --project <项目目录>
远程模式（Agent 在虚拟机、游戏在 Windows 主机，经 SSH 调用主机上的 devloop.py）：
    python3 tools/devloop_mcp.py --remote "ssh win" --remote-project "C:\\path\\to\\project" --remote-python py
"""
import argparse
import base64
import json
import os
import shlex
import subprocess
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent

TARGET_PROP = {"type": "string", "enum": ["fabric", "neoforge", "forge", "paper"],
               "description": "平台（默认见 devloop.json 的 default）"}

TOOLS = [
    {"name": "devloop_status",
     "description": "查看游戏状态：是否运行、加载器/版本、世界、玩家、TPS、客户端屏幕、上次重载结果、热替换能力（增强模式/Mixin agent）。",
     "inputSchema": {"type": "object", "properties": {"target": TARGET_PROP}}},
    {"name": "devloop_reload",
     "description": "增量编译模组并热重载到运行中的游戏：替换已加载的类，资源(assets)变化时自动 F3+T，数据(data)变化时自动 /reload。"
                    "返回编译错误（文件/行号）、替换的类、失败原因以及是否需要重启。",
     "inputSchema": {"type": "object", "properties": {
         "target": TARGET_PROP,
         "build": {"type": "boolean", "default": True, "description": "是否先编译（IDE 已编译时可设 false）"},
         "resources": {"type": "string", "enum": ["auto", "true", "false"], "default": "auto"},
         "data": {"type": "string", "enum": ["auto", "true", "false"], "default": "auto"}}}},
    {"name": "devloop_command",
     "description": "在游戏服务器主线程执行一条命令（OP 4 权限），返回命令反馈文本、success 与结果值。"
                    "可用于给物品、放方块、/execute if 断言、/data get 读取状态、/test runall 等。",
     "inputSchema": {"type": "object", "required": ["command"], "properties": {
         "target": TARGET_PROP,
         "command": {"type": "string", "description": "命令，可带或不带开头的 /"},
         "as": {"type": "string", "description": "执行者：server 或玩家名；默认单人游戏时为该玩家"},
         "waitMs": {"type": "integer", "description": "执行后继续收集异步输出的毫秒数"}}}},
    {"name": "devloop_logs",
     "description": "读取最近的游戏日志（含 DevLoop 事件）。可用 grep 过滤，或用 waitFor 正则等待某条日志出现。",
     "inputSchema": {"type": "object", "properties": {
         "target": TARGET_PROP,
         "tail": {"type": "integer", "default": 100},
         "grep": {"type": "string"},
         "waitFor": {"type": "string", "description": "正则；从现在开始等待匹配的日志/事件"},
         "timeout": {"type": "integer", "default": 60}}}},
    {"name": "devloop_test",
     "description": "启动独立的无界面 GameTest 服务器运行全部 GameTest，返回每项通过/失败及失败信息（不影响正在运行的游戏）。",
     "inputSchema": {"type": "object", "properties": {"target": TARGET_PROP}}},
    {"name": "devloop_start",
     "description": "在后台启动游戏（client 自动进入测试世界 / server 专用服务器），等待就绪后返回状态。",
     "inputSchema": {"type": "object", "required": ["side"], "properties": {
         "target": TARGET_PROP,
         "side": {"type": "string", "enum": ["client", "server"]},
         "untilWorld": {"type": "boolean", "default": True, "description": "客户端是否等到进入世界再返回"},
         "timeout": {"type": "integer", "default": 600}}}},
    {"name": "devloop_targets",
     "description": "列出可用平台（fabric / neoforge / forge / paper）及各自支持客户端还是服务端。",
     "inputSchema": {"type": "object", "properties": {"target": TARGET_PROP}}},
    {"name": "devloop_stop",
     "description": "正常关闭运行中的游戏（需要重启时先 stop 再 start）。",
     "inputSchema": {"type": "object", "properties": {"target": TARGET_PROP}}},
    {"name": "devloop_screenshot",
     "description": "客户端截图并返回图片，用于检查界面、渲染、贴图效果。",
     "inputSchema": {"type": "object", "properties": {"target": TARGET_PROP}}},
]


class Runner:
    def __init__(self, args):
        self.remote = shlex.split(args.remote) if args.remote else None
        self.remote_project = args.remote_project
        self.remote_python = args.remote_python
        self.project = args.project

    platform = None

    def devloop(self, argv, timeout=1800):
        if self.platform:
            argv = ["--target", self.platform, *argv]
        if self.remote:
            b64 = base64.b64encode(json.dumps(["--json", *argv]).encode()).decode()
            ps = (f"[Console]::OutputEncoding=[Text.Encoding]::UTF8; $env:PYTHONIOENCODING='utf-8'; $env:DEVLOOP_SOURCE='agent'; "
                  f"Set-Location -LiteralPath '{self.remote_project}'; "
                  f"{self.remote_python} tools\\devloop.py --args-b64 {b64}")
            cmd = [*self.remote, ps]
        else:
            cmd = [sys.executable, str(HERE / "devloop.py"), "--project", self.project, "--json", *argv]
        env = dict(os.environ, DEVLOOP_SOURCE="agent")
        p = subprocess.run(cmd, capture_output=True, timeout=timeout, env=env)
        out = p.stdout.decode("utf-8", errors="replace").strip()
        for line in reversed(out.splitlines()):
            line = line.strip()
            if line.startswith("{"):
                try:
                    return json.loads(line)
                except json.JSONDecodeError:
                    pass
        return {"ok": False, "error": "devloop 无有效输出", "stdout": out[-2000:],
                "stderr": p.stderr.decode("utf-8", errors="replace")[-2000:]}

    def read_file_b64(self, path):
        if self.remote:
            ps = f"[Convert]::ToBase64String([IO.File]::ReadAllBytes('{path}'))"
            p = subprocess.run([*self.remote, ps], capture_output=True, timeout=60)
            return p.stdout.decode().strip()
        return base64.b64encode(Path(path).read_bytes()).decode()


def call_tool(runner, name, args):
    if args.get("target"):
        runner.platform = args["target"]
    else:
        runner.platform = None
    if name == "devloop_status":
        return runner.devloop(["status"])
    if name == "devloop_reload":
        argv = ["reload"]
        if args.get("build") is False:
            argv.append("--no-build")
        for k in ("resources", "data"):
            if k in args:
                argv += [f"--{k}", str(args[k]).lower()]
        return runner.devloop(argv)
    if name == "devloop_command":
        argv = ["cmd", args["command"]]
        if args.get("as"):
            argv += ["--as", args["as"]]
        if args.get("waitMs"):
            argv += ["--wait", str(int(args["waitMs"]))]
        return runner.devloop(argv)
    if name == "devloop_logs":
        argv = ["logs", "--tail", str(args.get("tail", 100))]
        if args.get("grep"):
            argv += ["--grep", args["grep"]]
        if args.get("waitFor"):
            argv += ["--wait-for", args["waitFor"], "--timeout", str(args.get("timeout", 60))]
        r = runner.devloop(argv)
        if "items" in r:  # 压缩成纯文本行，节省上下文
            lines = []
            for it in r["items"]:
                lines.append(it.get("line") if it.get("type") == "log" else f"★ {it.get('event')} {json.dumps(it.get('data'), ensure_ascii=False)}")
            r = {"ok": True, "next": r.get("next"), "lines": lines}
        return r
    if name == "devloop_test":
        return runner.devloop(["test"])
    if name == "devloop_start":
        side = args.get("side") or "client"
        argv = ["start", side, "--timeout", str(args.get("timeout", 600))]
        if side == "client" and args.get("untilWorld", True):
            argv.append("--until-world")
        return runner.devloop(argv, timeout=int(args.get("timeout", 600)) + 60)
    if name == "devloop_targets":
        return runner.devloop(["targets"])
    if name == "devloop_stop":
        return runner.devloop(["stop"])
    if name == "devloop_screenshot":
        r = runner.devloop(["screenshot"])
        if r.get("ok") and r.get("path"):
            data = runner.read_file_b64(r["path"])
            if data:
                return {"__image__": data, "path": r["path"]}
        return r
    return {"ok": False, "error": f"未知工具 {name}"}


def send(msg):
    sys.stdout.write(json.dumps(msg, ensure_ascii=False) + "\n")
    sys.stdout.flush()


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--project", default=str(HERE.parent))
    ap.add_argument("--remote", default=os.environ.get("DEVLOOP_REMOTE"))
    ap.add_argument("--remote-project", default=os.environ.get("DEVLOOP_REMOTE_PROJECT"))
    ap.add_argument("--remote-python", default=os.environ.get("DEVLOOP_REMOTE_PYTHON", "py"))
    runner = Runner(ap.parse_args())

    for raw in sys.stdin:
        raw = raw.strip()
        if not raw:
            continue
        try:
            msg = json.loads(raw)
        except json.JSONDecodeError:
            continue
        mid, method = msg.get("id"), msg.get("method")
        if mid is None:
            continue  # 通知
        if method == "initialize":
            pv = (msg.get("params") or {}).get("protocolVersion", "2024-11-05")
            send({"jsonrpc": "2.0", "id": mid, "result": {
                "protocolVersion": pv,
                "capabilities": {"tools": {}},
                "serverInfo": {"name": "jinkra-mc-devloop", "version": "0.1.0"},
                "instructions": "Minecraft 模组/插件开发闭环（Fabric / NeoForge / Forge / Paper，用 target 参数选择平台）：改代码后调用 devloop_reload；用 devloop_command 在游戏里验证；"
                                "用 devloop_logs 查报错；用 devloop_test 跑 GameTest；needsRestart=true 时 stop 再 start。"}})
        elif method == "ping":
            send({"jsonrpc": "2.0", "id": mid, "result": {}})
        elif method == "tools/list":
            send({"jsonrpc": "2.0", "id": mid, "result": {"tools": TOOLS}})
        elif method == "tools/call":
            p = msg.get("params") or {}
            try:
                r = call_tool(runner, p.get("name"), p.get("arguments") or {})
            except Exception as e:
                r = {"ok": False, "error": f"{type(e).__name__}: {e}"}
            if "__image__" in r:
                content = [{"type": "image", "data": r["__image__"], "mimeType": "image/png"},
                           {"type": "text", "text": json.dumps({"ok": True, "path": r["path"]}, ensure_ascii=False)}]
                is_err = False
            else:
                content = [{"type": "text", "text": json.dumps(r, ensure_ascii=False, indent=1)}]
                is_err = r.get("ok") is False
            send({"jsonrpc": "2.0", "id": mid, "result": {"content": content, "isError": is_err}})
        else:
            send({"jsonrpc": "2.0", "id": mid, "error": {"code": -32601, "message": f"不支持的方法 {method}"}})


if __name__ == "__main__":
    main()
