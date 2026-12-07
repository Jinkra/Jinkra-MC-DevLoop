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

## 组成

| 模块 | 作用 |
|---|---|
| `devloop-core` | 通用 Java agent（`devloop-agent.jar`）：类热替换、资源/数据变更检测、本地控制接口（127.0.0.1 + 随机令牌）、日志/事件流 |
| `adapter-common` | 模组平台共用的适配逻辑（官方映射）：执行命令并收集输出、F3+T、/reload、截图、自动进入测试世界、后台不抢焦点、`/dev reload` |
| `devloop-fabric` / `neoforge/devloop-neoforge` / `forge/devloop-forge` | 各平台入口，把事件转发给公共逻辑 |
| `paper/devloop-paper` | Paper 插件适配层（Bukkit API） |
| `gradle/devloop-*.gradle` | 各平台的一行接入脚本：挂探针、生成运行配置、`devloopBuild` |
| `tools/devloop.py` | 命令行（Python 3，零依赖），`--target` 选平台 |
| `tools/devloop_mcp.py` | MCP Server，供 Agent 调用 |
| `tools/devloop_ui.py` + `tools/ui/` | 图形控制台，`DevLoop.bat` 一键打开 |
| `example-*` | 各平台的示例模组 / 插件与测试 |

## 图形控制台（推荐）

**双击项目根目录的 `DevLoop.bat`**，浏览器会打开 <http://127.0.0.1:25600>：

- 左上角 **切换平台**（Fabric / NeoForge / Forge / Paper），右上角 **启动 / 重启 / 停止**：后台启动带热重载的游戏，客户端自动进入超平坦创造测试世界。
- **保存即重载**（默认开启）：在 IDEA 里 Ctrl+S，控制台自动编译并载入游戏。「编译 → 替换类 → 资源 → 数据」四步依次变绿就是生效了；编译错误会列出文件和行号，需要重启时给出「一键重启」按钮。
- **日志**（可过滤、只看错误）、**命令控制台**（常用命令一键执行）、**测试**（无界面 GameTest）、**截图**、**重载历史**。
- 右侧 **动态** 时间线：控制台、文件保存、游戏内 `/dev reload`、命令行以及 Agent（MCP）的每一步操作都会显示，随时知道正在发生什么。
- 快捷键 `R`：立即重载。
- **后台启动不打扰**：由控制台 / `devloop start` 启动的游戏窗口不会抢焦点，也不会锁定鼠标；想亲自玩时点一下游戏窗口即可正常操作。窗口在后台时世界照常运转（不会自动暂停）。需要前台启动可用 `devloop start client --foreground`。

## 命令行快速开始（Windows 主机）

```bash
python tools/devloop.py start client      # 后台启动，自动创建/进入超平坦创造测试世界 "devloop"
# 修改 example-fabric/src/main/java/.../Greeting.java 的返回字符串
python tools/devloop.py reload            # 增量编译 + 热替换（约几十毫秒）+ 按需重载资源/数据
python tools/devloop.py cmd "example"     # 在游戏里执行命令，输出已经变了
```

游戏内也可以直接输入 `/dev reload`、`/dev status`。

### 常用命令

| 命令 | 说明 |
|---|---|
| `status` | 游戏/探针状态：世界、玩家、TPS、屏幕、热替换能力、上次重载结果 |
| `reload [--no-build] [--resources auto/true/false] [--data …]` | 编译并热重载；返回编译错误（文件:行号）、替换的类、失败原因、是否需重启 |
| `cmd "<命令>" [--as 玩家/server] [--wait 毫秒]` | 主线程执行命令（OP4），返回反馈文本、success、结果值 |
| `logs [--tail N] [--grep X] [-f] [--wait-for 正则 --timeout 秒]` | 查看/跟随/等待日志 |
| `watch [--logs]` | 实时事件流（重载、进出世界、数据重载……） |
| `test` | 独立无界面 GameTest 服务器跑全部测试，返回逐项结果 |
| `screenshot` | 客户端截图 |
| `start client/server [--until-world]`、`stop` | 启动 / 关闭 |

所有命令加 `--json` 输出机器可读结果；加 `--target neoforge|forge|paper` 选择平台（默认见 `devloop.json`）。
`targets` 列出平台；`accept-eula` 记录你已同意 [Minecraft EULA](https://aka.ms/MinecraftEULA)（启动开发服务端前需要，只记在本机）。

## 让 Agent 使用

把 `.mcp.json.example` 复制为 `.mcp.json`，Claude Code 打开项目即可使用 `jinkra-mc-devloop`。工具：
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

## 接入你自己的 Fabric 模组

1. `build.gradle` 中添加适配模组运行时依赖（本仓库内用 `project(path: ':devloop-fabric', configuration: 'namedElements')`，外部项目可用构建出的 jar：`modLocalRuntime files('libs/devloop-fabric-0.1.0.jar')`）。
2. 末尾加 `apply from: '<路径>/devloop-fabric.gradle'`，外部项目同时在 `gradle.properties` 设置 `devloop.agentJar=<devloop-agent.jar 路径>`。
3. 在项目根放 `devloop.json`（`module` 指向模组子项目，单模块项目留空）。

可选配置（`gradle.properties`）：`devloop.jbr`、`devloop.world`（`none` 关闭自动进世界）、`devloop.port`、`devloop.mixinAgent`、`devloop.background`。

## 接入 NeoForge / Forge / Paper 项目

- **NeoForge**（ModDevGradle）：`build.gradle` 末尾加 `ext.devloopModId = '<modid>'` 和 `apply from: '<路径>/devloop-neoforge.gradle'`，运行时依赖适配模组 jar。
- **Forge**（ForgeGradle 6）：同上，使用 `devloop-forge.gradle`；注意 Forge 1.21 要求类和资源输出到同一目录（见 `forge/example-forge/build.gradle`）。
- **Paper**（run-paper）：设置 `ext.devloopAdapterJar` 指向 `devloop-paper` 的 jar，再 `apply from: '<路径>/devloop-paper.gradle'`。
- 在 `devloop.json` 的 `targets` 里加一项，写明 `dir`、`module`、`runDirs`、`test`。

## 安全

控制接口只监听 `127.0.0.1`，每次启动生成随机令牌写入 `<运行目录>/.devloop/session.json`。仅用于开发环境，请勿把探针或适配模组放进正式整合包。
