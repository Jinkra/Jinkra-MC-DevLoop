# Jinkra MC DevLoop

Minecraft 模组 / 插件开发的**热重载 + 自动化测试**工具：改完代码一条命令载入运行中的游戏，不用重启；也能让 AI Agent（Claude Code 等）自己编译、重载、在游戏里执行命令验证、跑 GameTest、看日志和截图。

当前支持（均为 Minecraft 1.21.1，已实测）：

| 平台 | 目录 | 构建工具 | 测试 |
|---|---|---|---|
| **Fabric** | 根目录（`example-fabric`） | Fabric Loom 1.10 | Fabric GameTest（JUnit 报告） |
| **NeoForge** 21.1 | `neoforge/` | ModDevGradle 2.0 | NeoForge GameTest 服务器 |
| **Forge** 52.1 | `forge/` | ForgeGradle 6 | Forge GameTest 服务器 |
| **Paper**（插件） | `paper/` | run-paper 2.3 | JUnit（可接 MockBukkit） |

核心探针与加载器无关；三个模组平台共用 `adapter-common` 里的适配代码，各平台只做事件转发。

## 快速开始

只需要先装好 [Python](https://www.python.org/downloads/) 3.9 或更高版本。JDK 21、Gradle、Minecraft 和加载器都会自动下载。

**1. 下载本项目**

```bash
git clone https://github.com/Jinkra/Jinkra-MC-DevLoop.git
```

也可以在 GitHub 页面点 **Code → Download ZIP** 后解压。

**2. 打开控制台**

- Windows：双击 `DevLoop.bat`
- Linux / macOS：在项目目录执行 `./devloop.sh`

缺少 JDK 21 时会询问是否下载（约 200 MB，放在用户目录的 `.jdks`，不需要管理员权限）。准备好后浏览器会自动打开 <http://127.0.0.1:25600>。

**3. 点右上角的“启动”**

游戏会启动，并自动进入一个超平坦创造世界。第一次要下载游戏和依赖，需要几分钟到十几分钟，取决于网速。

**4. 改一行代码，按 Ctrl+S**

打开 `example-fabric/src/main/java/dev/mcdevloop/example/Greeting.java`，修改返回的文字并保存。控制台会自动编译并载入游戏。在控制台的命令框输入 `example`，就能看到新的文字。

**5. 点“测试”**

会另外启动一个没有界面的服务器，运行全部 GameTest 并列出每项结果。

## 接入自己的模组或插件

```bash
./devloop.sh init 你的项目目录
```

Windows 上执行 `.\DevLoop init 你的项目目录`。

它会识别项目类型，并实际构建一次确认能用（第一次需要几分钟）。**不会修改你的 `build.gradle`**，只在项目里新增 `devloop.json`、启动脚本和 Agent 配置。项目需要更高版本的 JDK 时也会自动下载。之后在你的项目里双击 `DevLoop.bat` 或执行 `./devloop.sh`，用法和上面完全一样。

| 项目类型 | 要求 |
|---|---|
| Fabric 模组 | Fabric Loom，Minecraft 1.21 或 1.21.1，已依赖 Fabric API |
| NeoForge 模组 | ModDevGradle，Minecraft 1.21.1 |
| Forge 模组 | ForgeGradle 6，Minecraft 1.21.1 |
| Paper / Spigot 插件 | Gradle 项目，依赖 `paper-api` 或 `spigot-api`，1.21 及以上 |

暂不支持 Maven 项目、Architectury Loom 和其他 Minecraft 版本的模组，执行 `init` 时会直接说明原因。多加载器项目的每个子项目会各成为一个平台，可以在控制台左上角切换。

取消接入：删除 `devloop.json`、`devloop.sh`、`DevLoop.bat` 和 `.mcp.json`。

## 控制台能做什么

- **保存即重载**（默认开启）：依次显示“编译 → 替换类 → 资源 → 数据”四步。编译错误会列出文件和行号，需要重启时会出现“一键重启”。
- **日志、命令、测试、截图、重载历史**都在同一个页面。左上角切换平台，快捷键 `R` 立即重载。
- **动态**时间线会显示控制台、命令行、游戏内 `/dev reload` 和 Agent 的每一步操作。
- 从控制台启动的游戏不会抢焦点，也不会锁鼠标，窗口在后台时世界照常运转。想玩时点一下游戏窗口即可。

## 命令行

所有功能都可以用命令完成。以下以 Linux / macOS 为例，Windows 把 `./devloop.sh` 换成 `.\DevLoop`。

```bash
./devloop.sh setup
```

```bash
./devloop.sh start client
```

```bash
./devloop.sh reload
```

```bash
./devloop.sh cmd "example"
```

```bash
./devloop.sh test
```

### 全部命令

| 命令 | 说明 |
|---|---|
| `setup` | 检查环境，缺少 JDK 21 时自动安装，并生成 Agent 配置 |
| `init <项目目录>` | 接入已有的模组或插件 |
| `status` | 游戏/探针状态：世界、玩家、TPS、屏幕、热替换能力、上次重载结果 |
| `reload [--no-build] [--resources auto/true/false] [--data …]` | 编译并热重载；返回编译错误（文件:行号）、替换的类、失败原因、是否需重启 |
| `cmd "<命令>" [--as 玩家/server] [--wait 毫秒]` | 主线程执行命令（OP4），返回反馈文本、success、结果值 |
| `logs [--tail N] [--grep X] [-f] [--wait-for 正则 --timeout 秒]` | 查看/跟随/等待日志 |
| `watch [--logs]` | 实时事件流（重载、进出世界、数据重载……） |
| `test` | 独立无界面 GameTest 服务器跑全部测试，返回逐项结果 |
| `screenshot` | 客户端截图 |
| `start client/server [--until-world]`、`stop` | 启动 / 关闭 |

所有命令加 `--json` 输出机器可读结果；加 `--target neoforge`、`--target forge` 或 `--target paper` 选择平台，参数写在子命令前面，例如 `./devloop.sh --target paper start server`。默认平台见 `devloop.json`。
`targets` 列出平台；`accept-eula` 记录你已同意 [Minecraft EULA](https://aka.ms/MinecraftEULA)（启动开发服务端前需要，只记在本机）。

## 让 Agent 使用

执行一次 `setup` 会生成 `.mcp.json`，用 `init` 接入的项目会自动生成。之后用 Claude Code 打开项目就能使用 `jinkra-mc-devloop`。工具：
`devloop_status`、`devloop_reload`、`devloop_command`、`devloop_logs`、`devloop_test`、`devloop_start`、`devloop_stop`、`devloop_screenshot`（直接返回图片）。

Agent 在虚拟机 / 另一台机器、游戏在 Windows 主机时，用远程模式（经 SSH 调用主机上的 devloop.py）：

```json
{ "mcpServers": { "jinkra-mc-devloop": { "command": "python3", "args": [
  "tools/devloop_mcp.py", "--remote", "ssh <主机>", "--remote-project", "C:\\path\\to\\project", "--remote-python", "py"
] } } }
```

## 能热重载什么

| 修改 | 结果 |
|---|---|
| 方法体内的代码 | ✅ 即时生效 |
| Mixin（已默认挂载 Mixin agent） | ✅ 方法体级修改 |
| 贴图、模型、语言文件（assets） | ✅ 自动 F3+T |
| 配方、战利品表、标签等（data） | ✅ 自动 /reload |
| 新增类 | ✅ 首次使用时加载 |
| 增删方法 / 字段、改签名 | ⚠ 需 JetBrains Runtime：`gradle.properties` 加 `devloop.jbr=true` 并在 IDEA 里下载 JBR 21；否则报告 `needsRestart` |
| 注册新方块 / 物品 / 实体等注册表内容、静态初始化 | ❌ 必须重启（`stop` 后 `start`，会自动回到原存档） |

## 网络与路径说明

- 开了系统代理（如 127.0.0.1:7890）时，devloop 会自动把它传给 Gradle；也可在 `devloop.json` 里写 `"proxy": "host:port"`。
- 项目路径含中文时：Paper 的 `gradle.properties` 使用 `-Dfile.encoding=COMPAT`，否则 Gradle 测试进程在 Windows 上会找不到类。

## 手动接入

`init` 不适用时，可以自己在 `build.gradle` 里接入。先构建需要的 jar，再在末尾加上对应平台的脚本：

- **Fabric**：运行时依赖 `modLocalRuntime files('devloop-fabric-0.1.0.jar')`，再 `apply from: '<路径>/devloop-fabric.gradle'`。
- **NeoForge / Forge**：运行时依赖适配层 jar，加 `ext.devloopModId = '<modid>'`，再应用 `devloop-neoforge.gradle` 或 `devloop-forge.gradle`。
- **Paper**：设置 `ext.devloopAdapterJar` 指向 `devloop-paper` 的 jar，再应用 `devloop-paper.gradle`。

同时在 `gradle.properties` 设置 `devloop.agentJar=<devloop-agent.jar 路径>`，在项目根目录放一份 `devloop.json`，写法参考本仓库。

可选配置（`gradle.properties`）：`devloop.jbr`、`devloop.world`（`none` 关闭自动进世界）、`devloop.port`、`devloop.mixinAgent`、`devloop.background`。

## 组成

| 模块 | 作用 |
|---|---|
| `devloop-core` | 通用 Java agent（`devloop-agent.jar`）：类热替换、资源/数据变更检测、本地控制接口（127.0.0.1 + 随机令牌）、日志/事件流 |
| `adapter-common` | 模组平台共用的适配逻辑（官方映射）：执行命令并收集输出、F3+T、/reload、截图、自动进入测试世界、后台不抢焦点、`/dev reload` |
| `devloop-fabric` / `neoforge/devloop-neoforge` / `forge/devloop-forge` | 各平台入口，把事件转发给公共逻辑 |
| `paper/devloop-paper` | Paper 插件适配层（Bukkit API） |
| `gradle/devloop-*.gradle` | 各平台的一行接入脚本：挂探针、生成运行配置、`devloopBuild` |
| `tools/devloop.py` | 命令行（Python 3，零依赖） |
| `tools/devloop_setup.py` + `gradle/devloop-init.gradle` | `setup` 与 `init`：准备环境、接入已有项目 |
| `tools/devloop_mcp.py` | MCP Server，供 Agent 调用 |
| `tools/devloop_ui.py` + `tools/ui/` | 图形控制台 |
| `example-*` | 各平台的示例模组 / 插件与测试 |

## 安全

控制接口只监听 `127.0.0.1`，每次启动生成随机令牌写入 `<运行目录>/.devloop/session.json`。仅用于开发环境，请勿把探针或适配模组放进正式整合包。
