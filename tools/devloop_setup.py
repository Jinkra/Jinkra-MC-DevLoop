"""首次使用的准备工作：检查环境、安装 JDK 21、接入已有的模组 / 插件项目。"""
import hashlib
import json
import os
import platform
import re
import shutil
import sys
import tarfile
import tempfile
import urllib.request
import zipfile
from pathlib import Path

import devloop as dl

HOME = Path(__file__).resolve().parent.parent
USER_AGENT = "jinkra-mc-devloop (https://github.com/Jinkra/Jinkra-MC-DevLoop)"


# ----------------------------------------------------------------------------- JDK

def _open(url, timeout=60):
    return urllib.request.urlopen(urllib.request.Request(url, headers={"User-Agent": USER_AGENT}), timeout=timeout)


def _download(url, target, size):
    digest = hashlib.sha256()
    done = shown = 0
    with _open(url) as r, open(target, "wb") as f:
        while chunk := r.read(1 << 18):
            f.write(chunk)
            digest.update(chunk)
            done += len(chunk)
            percent = done * 100 // size if size else 0
            if percent >= shown + 10:
                shown = percent // 10 * 10
                print(f"  已下载 {shown}%", file=sys.stderr, flush=True)
    return digest.hexdigest()


def install_jdk(version=21):
    """下载 Eclipse Temurin JDK 到用户目录的 .jdks（IDEA 也使用这个位置），校验 SHA-256。不需要管理员权限。"""
    system = {"Windows": "windows", "Linux": "linux", "Darwin": "mac"}.get(platform.system())
    arch = {"x86_64": "x64", "amd64": "x64", "aarch64": "aarch64", "arm64": "aarch64"}.get(platform.machine().lower())
    if not system or not arch:
        raise RuntimeError(f"没有适合 {platform.system()} {platform.machine()} 的自动安装包，请手动安装 JDK {version}")
    with _open(f"https://api.adoptium.net/v3/assets/latest/{version}/hotspot?architecture={arch}&image_type=jdk&os={system}"
               "&vendor=eclipse") as r:
        package = json.loads(r.read().decode("utf-8"))[0]["binary"]["package"]
    base = Path.home() / ".jdks"
    base.mkdir(parents=True, exist_ok=True)
    urls = [package["link"],
            f"https://mirrors.tuna.tsinghua.edu.cn/Adoptium/{version}/jdk/{arch}/{system}/{package['name']}"]
    with tempfile.TemporaryDirectory(dir=base) as tmp:
        archive = Path(tmp) / package["name"]
        error = None
        for url in urls:
            print(f"下载 {package['name']}（{package['size'] // 1048576} MB）", file=sys.stderr, flush=True)
            try:
                if _download(url, archive, package["size"]) == package["checksum"]:
                    break
                error = "文件校验失败"
            except OSError as e:
                error = e
            print(f"  {error}，换一个下载源", file=sys.stderr, flush=True)
        else:
            raise RuntimeError(f"JDK 下载失败: {error}")
        unpacked = Path(tmp) / "jdk"
        if archive.suffix == ".zip":
            with zipfile.ZipFile(archive) as z:
                z.extractall(unpacked)
        else:
            with tarfile.open(archive) as t:
                t.extractall(unpacked)
        source = next(unpacked.iterdir())
        target = base / f"temurin-{source.name}"
        if not target.exists():
            shutil.move(str(source), str(target))
    home = target / "Contents" / "Home"
    return str(home if home.is_dir() else target)


# ----------------------------------------------------------------------------- setup

def mcp_config(project):
    return {"mcpServers": {"jinkra-mc-devloop": {
        "command": sys.executable, "args": [str(HOME / "tools" / "devloop_mcp.py"), "--project", str(project)]}}}


def write_mcp(project):
    """写入 Agent 用的 .mcp.json；已有文件时不改动。返回是否新建。"""
    f = project / ".mcp.json"
    if f.exists():
        return False
    f.write_text(json.dumps(mcp_config(project), ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    return True


def ensure_jdk(cfg, ask=False):
    jdk = dl.find_jdk(cfg)
    if jdk:
        return jdk, False
    version = dl.jdk_version(cfg)
    if ask and sys.stdin.isatty():
        answer = input(f"没有找到 JDK {version}。现在下载 Eclipse Temurin JDK {version}（约 200 MB）到 ~/.jdks 吗？[Y/n] ").strip().lower()
        if answer not in ("", "y", "yes"):
            raise RuntimeError(f"需要 JDK {version}。可以自己安装，或重新运行 setup")
    return install_jdk(version), True


def setup(root, cfg):
    jdk, installed = ensure_jdk(cfg)
    created = write_mcp(root)
    return {"ok": True, "python": platform.python_version(), "jdk": jdk, "jdkInstalled": installed, "jdkVersion": dl.jdk_version(cfg),
            "mcp": str(root / ".mcp.json"), "mcpCreated": created, "platform": cfg["target"]}


# ----------------------------------------------------------------------------- init：接入已有项目

# 按构建脚本里的插件识别平台
PLATFORMS = (
    ("neoforge", re.compile(r"net\.neoforged\.moddev(?!\.legacyforge)")),
    ("forge", re.compile(r"net\.minecraftforge\.gradle")),
    ("fabric", re.compile(r"fabric-loom|net\.fabricmc\.fabric-loom")),
    ("paper", re.compile(r"io\.papermc\.paperweight\.userdev|xyz\.jpenilla\.run-paper|paper-api|spigot-api")),
)
SETTINGS = {
    "fabric": {"runDirs": {"client": "run", "server": "run-server"},
               "test": {"task": "runGametest", "report": "build/gametest/junit.xml"}},
    "neoforge": {"runDirs": {"client": "run", "server": "run-server"}, "test": {"task": "runGameTestServer"}},
    "forge": {"runDirs": {"client": "run", "server": "run-server"}, "test": {"task": "runGameTestServer"}},
    "paper": {"runDirs": {"server": "run"}, "test": {"task": "test", "junitDir": "build/test-results/test"}},
}
MC_VERSION = re.compile(r"""^\s*(?:def\s+|val\s+)?(?:minecraft_version|minecraftVersion|mc_version|mcVersion|minecraft)\s*=\s*["']?(\d+(?:\.\d+)+)""",
                        re.M)


def _read(path):
    try:
        return path.read_text(encoding="utf-8", errors="replace")
    except OSError:
        return ""


def _strip_comments(text):
    return re.sub(r"/\*.*?\*/|(?<!:)//[^\n]*", "", text, flags=re.S)


def detect(project):
    """返回 [(平台, 子项目名)]。版本目录里的插件别名会替换成真实插件名再识别。"""
    catalog = {}
    for name, plugin in re.findall(r"""^\s*([\w.-]+)\s*=\s*(?:\{[^}\n]*?(?:id|module|name)\s*=\s*)?["']([^"':]+)""",
                                   _read(project / "gradle" / "libs.versions.toml"), re.M):
        catalog[re.sub(r"[-_]", ".", name)] = plugin
    found = []
    folders = [project] + sorted(d for d in project.iterdir() if d.is_dir() and not d.name.startswith("."))
    for folder in folders:
        text = "".join(_strip_comments(_read(folder / name)) for name in ("build.gradle", "build.gradle.kts"))
        # 只声明版本、不应用插件的行不算
        text = "\n".join(line for line in text.splitlines() if not re.search(r"apply\s*\(?\s*false", line))
        text += "\n".join(catalog.get(alias, "") for alias in re.findall(r"libs\.(?:plugins\.)?([\w.]+)", text))
        for name, pattern in PLATFORMS:
            if pattern.search(text):
                found.append((name, "" if folder == project else folder.name))
                break
    return found


def mod_id(folder, project):
    for name in ("neoforge.mods.toml", "mods.toml"):
        for f in [folder / "src/main/resources/META-INF" / name, folder / "src/main/templates/META-INF" / name]:
            m = re.search(r"""^\s*modId\s*=\s*["']([^"']+)""", _read(f), re.M)
            if m and "${" not in m.group(1):
                return m.group(1)
    values = {**dl.properties(project / "gradle.properties"), **dl.properties(folder / "gradle.properties")}
    return values.get("mod_id") or values.get("modId")


LAUNCH_SH = """#!/bin/sh
# 由 Jinkra MC DevLoop 生成，只在本机有效
exec sh "{home}/devloop.sh" --project "$(cd "$(dirname "$0")" && pwd)" "$@"
"""
LAUNCH_BAT = """@echo off\r
rem 由 Jinkra MC DevLoop 生成，只在本机有效\r
chcp 65001 >nul\r
call "{home}\\DevLoop.bat" --project "%~dp0." %*\r
if "%~1"=="" pause\r
"""


def _exclude(project, names):
    """把本机文件加到 .git/info/exclude，不改动项目自己的 .gitignore。"""
    info = project / ".git" / "info"
    if not (project / ".git").is_dir():
        return
    info.mkdir(exist_ok=True)
    f = info / "exclude"
    text = _read(f)
    missing = [n for n in names if n not in text.splitlines()]
    if missing:
        with f.open("a", encoding="utf-8") as out:
            out.write(("" if text.endswith("\n") or not text else "\n") + "\n".join(missing) + "\n")


def init(path):
    project = Path(path).expanduser().resolve()
    if not project.is_dir():
        return {"ok": False, "error": f"找不到文件夹 {project}"}
    if project == HOME:
        return {"ok": False, "error": "这是 DevLoop 自己的目录，不需要 init"}
    if (project / "devloop.json").exists():
        return {"ok": False, "error": f"{project} 已经有 devloop.json。要重新接入请先删除它"}
    found = detect(project)
    if not found:
        maven = "。这是 Maven 项目，目前只支持 Gradle" if (project / "pom.xml").exists() else \
            "。支持使用 Fabric Loom、ModDevGradle、ForgeGradle 6 的模组，以及依赖 paper-api 或 spigot-api 的 Gradle 插件"
        return {"ok": False, "error": f"没有识别出项目类型{maven}"}

    version = MC_VERSION.search(_read(project / "gradle.properties")) \
        or MC_VERSION.search(_read(project / "gradle" / "libs.versions.toml"))
    version = version.group(1) if version else None
    mods = [name for name, _ in found if name != "paper"]
    if mods and version not in (None, "1.21", "1.21.1"):
        return {"ok": False, "error": f"这个模组使用 Minecraft {version}，DevLoop 的模组适配目前只支持 1.21.1"}

    targets = {}
    for name, module in found:
        target = {"dir": ".", "module": module, "inject": name, **SETTINGS[name]}
        mid = mod_id(project / module, project) if name in ("neoforge", "forge") else None
        if mid:
            target["modId"] = mid
        targets[name if name not in targets else f"{name}-{module}"] = target

    cfg = {"default": next(iter(targets)), "targets": targets}
    ensure_jdk({})
    for name in {t["inject"] for t in targets.values()}:
        error = build_jars(name)
        if error:
            return {"ok": False, "error": "DevLoop 适配文件构建失败", "output": error}

    # 实际构建一次，确认接入有效，同时下载好依赖
    print("构建你的项目…", file=sys.stderr, flush=True)
    for target in targets.values():
        task = dl.gradle_task(target, "devloopBuild")
        r = dl.run_gradle(project, [task], cfg={**cfg, **target})
        needs = re.search(r"at least JVM runtime version (\d+)", "\n".join(r["_all"]))
        if not r["ok"] and needs and int(needs.group(1)) != dl.jdk_version(cfg):
            cfg["jdk"] = int(needs.group(1))
            ensure_jdk(cfg)
            r = dl.run_gradle(project, [task], cfg={**cfg, **target})
        if not r["ok"]:
            errors = [f"{e['file']}:{e['line']} {e['message']}" for e in r["errors"]]
            return {"ok": False, "error": "你的项目没有构建成功，没有写入任何接入文件", "output": errors or r["output"]}

    (project / "devloop.json").write_text(json.dumps(cfg, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    created = ["devloop.json", "devloop.sh", "DevLoop.bat"]
    sh = project / "devloop.sh"
    sh.write_text(LAUNCH_SH.format(home=HOME.as_posix()), encoding="utf-8", newline="\n")
    sh.chmod(0o755)
    (project / "DevLoop.bat").write_text(LAUNCH_BAT.format(home=HOME), encoding="utf-8", newline="")
    if write_mcp(project):
        created.append(".mcp.json")
    _exclude(project, created[1:] + [".devloop/", "run-server/"])
    return {"ok": True, "project": str(project), "targets": list(targets), "created": created,
            "minecraft": version}


# ----------------------------------------------------------------------------- 注入到外部项目的文件

def jar_paths(name):
    version = dl.properties(HOME / "gradle.properties").get("devloop_version", "0.1.0")
    adapter = HOME / (f"devloop-{name}" if name == "fabric" else f"{name}/devloop-{name}")
    return (HOME / "devloop-core/build/libs" / f"devloop-agent-{version}.jar",
            adapter / "build/libs" / f"devloop-{name}-{version}.jar")


def _jars_current(name):
    """构建产物存在，且没有比它更新的源码（更新 DevLoop 后需要重新构建）。"""
    agent, adapter = jar_paths(name)
    adapter_sources = [adapter.parents[2] / "src"] + ([HOME / "adapter-common" / "src"] if name != "paper" else [])
    for jar, folders in ((agent, [HOME / "devloop-core" / "src"]), (adapter, adapter_sources)):
        if not jar.exists():
            return False
        if any(f.stat().st_mtime > jar.stat().st_mtime for d in folders for f in d.rglob("*") if f.is_file()):
            return False
    return True


def build_jars(name, force=True):
    """构建探针和适配层，成功返回 None，失败返回日志。"""
    if not force and _jars_current(name):
        return None
    print("构建 DevLoop 适配文件（首次需要下载依赖）…", file=sys.stderr, flush=True)
    jobs = [("devloop-core", "jar"), (".", ":devloop-fabric:remapJar") if name == "fabric" else (name, f":devloop-{name}:jar")]
    for folder, task in jobs:
        r = dl.run_gradle(HOME, [task], cfg={"dir": folder})
        if not r["ok"]:
            return r["output"]
    for jar in jar_paths(name):
        jar.touch()  # Gradle 判断无需重建时不会更新时间
    return None


def inject_args(cfg):
    """外部项目不改 build.gradle，由 Gradle 初始化脚本挂上探针和适配层。"""
    name = cfg.get("inject")
    if not name:
        return []
    agent, adapter = jar_paths(name)
    args = ["-I", str(HOME / "gradle" / "devloop-init.gradle"), f"-Pdevloop.home={HOME}", f"-Pdevloop.platform={name}",
            f"-Pdevloop.module={cfg['module']}", f"-Pdevloop.agentJar={agent}", f"-Pdevloop.adapterJar={adapter}"]
    if cfg.get("modId"):
        args.append(f"-Pdevloop.modId={cfg['modId']}")
    return args
