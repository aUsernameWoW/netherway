# mod — 凭证下发与连接升级

让玩家零配置享受 P2P：先通过既有的中转隧道正常连上服务器，服务端在登录后
下发 P2P 凭证，客户端在后台打洞，成功了才切过去，失败就安静地留在原线路上。

从第二次启动起体验更进一步：下发过的凭证会按 Minecraft 服务入口缓存在本地，
游戏加载期间 `WarmupController` 就为各服务提前建联。隧道已经就绪且比速通过时，玩家点击
原服务器条目会直接从本地隧道进服，不再经历登录后的断线重连；真实入口仍原样
保存在 `servers.dat`，供下次启动预取和失败回退。玩家在预热完成前已经进服时，
直连两轮比速均明显更快时才切换（至少 10 ms 且 20%，默认上限 250 ms，详见[客户端设置](../docs/zh-CN/README.md#直连延迟过高或使用了虚拟网卡)）。预认证可以有界并行，因为它只是短 TCP 请求；真正的 NAT
打洞严格串行，避免多个 agent 争抢 UDP 映射。建成的隧道则可以同时保持。
凭证轮换只重建对应服务的隧道，其他服务不受影响。

这里不做收藏、排序、测速排名或自动选服：mod 只在玩家选定服务后解析连接路线。
关闭 `client.replaceServerEntries` 可改回为每个服务维护独立直连条目的模式。

凭证不随客户端分发，而是玩家通过服务器既有的正版验证 / 白名单之后才拿到。
**能拿到密钥的必然是有权进服的人，于是不需要另建一套鉴权。**（缓存落盘
刻意不加密：密钥与密文必然同机，加密对玩家本人只是混淆；止损靠服务端轮换，
见 forge README 的 `sessionKey=auto`。）

## 为什么分成 core 和适配层

`core` 里没有任何 Minecraft 类型。真正碰游戏 API 的只有三件事——收发自定义
消息、玩家登录事件、触发重连——它们被收敛到 `ClientBridge` 这一个接口里。

于是换版本、换加载器时，只需重写那个薄薄的适配层，core 原样复用：

```
core/                      纯 Java 8，零第三方依赖，可脱离游戏测试
platform/forge-1.7.10/     第一个平台，RetroFuturaGradle
platform/forge-1.12.2/     与 1.7.10 逐类同构
platform/modern/           1.16.5 / 1.18.2 / 1.20.1，一套源码同时编 Forge+Fabric
platform/bukkit/           仅服务端的 Spigot/Paper 插件，复用 modern 的服务端半边
```

两个关键决策让这件事成立：

**凭证编解码用裸字节**（`Credentials` 里的 `DataOutputStream`），不碰任何加载器的
序列化机制。Forge 在 1.13 之后把网络 API 整个重写过，绑上去意味着每换一个版本
就要重写一遍编解码；而裸字节在所有加载器所有版本上都一样，适配层只需负责搬运
`byte[]`。凭证走的是 Minecraft 原生的自定义频道，这个机制 Bukkit/Spigot/Paper
插件、Sponge 插件、Forge/Fabric mod 甚至 BungeeCord/Velocity 代理都能收发，
所以服务端那半几乎能覆盖所有平台。凭证是「backend 标识 + 参数表」，
core 不解释参数、只原样转交 agent——将来换别的隧道方案，
core 与适配层同样零改动。

**core 零第三方依赖**，连 JSON 解析都是手写的（`Json`，约 150 行）。Minecraft
自带 Gson，但依赖它就等于依赖 Minecraft；而 1.7.10 的类路径上挤着几百个 mod，
多一个库就多一分冲突风险。

## 各类职责

| 类 | 职责 |
|---|---|
| `Platform` | 识别系统与架构，决定取哪个 agent 二进制 |
| `BinaryStore` | 从 jar 释放二进制，文件名带内容摘要 |
| `AgentProcess` | 启动 agent 子进程，读状态、管生命周期 |
| `AgentEvent` / `Json` | 解析 agent 的逐行 JSON 状态输出 |
| `Credentials` | 凭证（backend 标识 + 参数表 + 客户端来源入口）与跨版本安全的编解码 |
| `CredentialCache` | 凭证的本地缓存，供下次启动预热（明文落盘、仅属主可读写）；agent 报 `backend_unknown` 的凭证会被驱逐 |
| `WarmupController` | 启动期预热：多服务串行打洞、同时守望已建立隧道，与升级状态机刻意分离 |
| `UpgradeController` | 状态机：何时升级、何时放弃；复用/采认预热隧道 |
| `ClientBridge` | 唯一的平台适配接口 |
| `Timings` | 可调时间参数，默认值来自实测 |

## 三个不显然的实现细节

**必须消费 agent 的 stderr，且不能丢弃内容。** 管道缓冲区填满后子进程写日志会
永久阻塞，表现为隧道莫名卡住；而内容直接丢掉的话，agent 启动失败时排查就只剩
「进程退出了」这种毫无信息量的结论——开发时正是靠补上 stderr 尾部才定位到
一次「未知子命令」的问题。现在保留最近 8 行并附在失败原因里。

**必须识别重复下发的凭证。** 切换连接后玩家会重新登录一次，服务端会再下发一次
凭证；不加判断就会陷入「升级→重连→再升级」的死循环。`UpgradeController` 按
`Credentials.dedupKey()`（backend + Minecraft 入口 + 房间名）去重；旧缓存没有
入口信息时才退回 legacy 键。这样不同服务即使共用 backend/room 也不会互相覆盖。

**连接切换必须回到游戏主线程。** agent 的状态事件到达时在后台线程，在那里动
网络管理器会引发难以复现的崩溃，所以走 `ClientBridge.runOnGameThread`。

## 验证状态

`SelfTest` 共 644 项，覆盖平台识别（含转译兜底）、二进制释放与旧版残留清理、
遥测维度（backend/NAT 归一化、serve 就绪/告警标记契约、基础模式抹除）、
JSON 转义、事件解析容错、凭证往返（含中文与
任意 backend）、v1 布局的干净拒绝与前向兼容、命令行构造（`tunnel` 只带
`-backend`/`-O`）、时间参数回填、状态机去重与
复位竞态（shutdown 后过期 worker 不得覆写状态）、凭证缓存（往返/最近优先/
损坏清理/上限/旧键迁移/不支持 backend 的驱逐）、多服务预取、并存预热隧道的
复用与采认、预认证帧的编解码与嗅探、会合点信令的首字节判定（MQTT CONNECT）
及 gonc 凭证的 `brokers=origin` 占位补齐。
刻意不依赖 JUnit，一条 javac + java 就能跑：

```bash
JAVA8=/path/to/jdk8
$JAVA8/bin/javac -encoding UTF-8 -d build/classes $(find core/src -name "*.java")
$JAVA8/bin/java -cp build/classes cn.ripplecraft.netherway.core.SelfTest
```

**兼容性已实测**：用 Java 8 编译的字节码曾在 **Java 8 / 17 / 21 / 25**
上全部通过（早期 87 项）；当前 554 项由 CI 在 8/17/21/25
四个 JVM 上跑。Forge 1.7.10 客户端无论仍使用 Java 8，还是借助兼容工具链运行在
现代 JVM 上，都只会经过这些公共稳定 API。
代码只用 `ProcessBuilder`、`java.nio.file`、`java.net` 这类公共稳定 API，
不碰 `sun.misc.*` 和 JDK 内部反射（Java 16+ 的强封装会直接拒绝）。

**端到端**：跨网络的真实打洞不在 SelfTest 覆盖范围内（它需要两台处于不同
网络位置的机器）；链路的每一环——二进制释放、进程启动、JSON 解析、错误传播、
agent 自身建链——都单独验证过，整链的真机记录见 `docs/field-notes.md`。
