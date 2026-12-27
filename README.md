# APKSIMX

**APKSIM 增强兼容性研发项目**：以酷狗音乐 Android APK 为首个真实应用验收目标，逐步增强 Linux x86_64 环境下的 Android 应用运行兼容性。

> 当前阶段：已纳入 APKSIM 上游运行时源码快照并建立静态分析、双架构测试和兼容性诊断工具；仍不代表已经实现 ARM 原生库翻译、真实 Android 多进程或完整 Android 系统。

## 项目目标

APKSIMX 面向服务器 / Linux Docker 场景，研究并实现 APKSIM 的兼容性增强。首要目标不是“让 APK 通过静态检查”，而是建立可重复的运行时验收能力：

1. APK 静态兼容性分析与风险分级。
2. Android Framework / Context / 存储 API 兼容性修复。
3. Activity、Service、BroadcastReceiver、ContentProvider 组件生命周期与进程语义增强。
4. 原生 ABI 能力检测与可行的兼容方案评估。
5. MMKV、Tinker 等原生组件的独立验证。
6. 自动化启动、登录前置、页面加载、搜索、播放和音频输出测试。

## 首个验收样本：酷狗音乐

用户提供的 APK 检测基线（2026-12-22）：

- 包名：`com.kugou.android`
- APK SHA-256：`aacc76d9161669ba84f76afa5d31b62855921dbfc1fab97c760fe2b870f90ae0`
- ABI：仅 `arm64-v8a`
- DEX：24
- Native libraries：81
- MMKV：`lib/arm64-v8a/libmmkv.so`（483,120 bytes）
- minSdk：22；targetSdk：30
- APKSIM 镜像：`ghcr.io/aglose/apksim:0.102.0`
- 宿主：Linux x86_64

该样本在现有环境中报告无 x86_64 库（likely blocker），并报告 WebView 空白、部分 Framework 默认实现等限制。多进程 Provider 的基础执行和路由已有自动化覆盖，但酷狗真实 APK 仍待授权实机验收。详见 [兼容性基线](docs/compatibility/kugou-baseline.md)。

## 重要技术原则

- **不把静态兼容报告等同于运行成功。** 每个结论必须有可复现命令、日志和验收结果。
- **先识别阻塞层，再改代码。** Java API 缺失、Android Framework 语义、进程模型和 ELF ABI 是不同层次的问题。
- **不承诺 ARM64 二进制可直接在 x86_64 执行。** 必须通过实测确定原生库翻译、重编译、替代实现或真实 ARM64 主机路线。
- **不伪造系统能力。** 对无法真实实现的 Camera、WebView、Binder、MediaCodec、Play Services 等能力明确标记 unsupported / partial。
- **优先增量兼容。** 保留上游 APKSIM 的轻量架构；只有经过原型和基准证明后才引入更重的运行时组件。
- **合法使用 APK。** 测试样本由使用者合法提供；不绕过账号、付费、DRM 或服务端访问控制。

## 当前多进程能力

| 能力 | 状态 | 证据 / 边界 |
|---|---|---|
| Manifest 进程与 Provider authority 解析 | 已实现 | 进程执行计划及唯一 authority 路由 |
| 同 APK 次级 JVM | 已实现 | 独立 OS PID、共享 app-data slot、READY 握手 |
| 次级进程 Provider 初始化与 endpoint 发布 | 已实现 | Provider 在声明进程初始化，原子发布 Binder endpoint |
| ContentResolver 基础路由 | 部分实现 | getType/call/query/insert/update/delete；PR #59 |
| 子进程 crash/restart | 已实现基础恢复 | 重新启动并获取新 endpoint generation |
| bulkInsert / applyBatch | 已实现 | 操作结果透传；事务原子性由 Provider 自身负责 |
| Cursor 分页 / notification URI / observer | 已实现 | 32 行 / 256 KiB 有界分页；observer 生命周期和 child restart 重连有回归 |
| 文件 / Asset 描述符 | 已实现 | 普通与 typed open；大文件通过 FD 流式传输，保留 offset / length |
| CancellationSignal | 已实现 | query request ID + one-way cancel；遵循 Provider 合作式取消 |
| Provider 权限 / URI grant | 部分实现 | exported、read/write、PathPermission、grant path-pattern 与 signature signer 已覆盖；dangerous runtime、privileged/system-only、签名轮换 lineage 尚未完整模拟 |
| Binder calling identity | 部分实现 / 验收中 | UID/PID/package 端到端回归在 PR #86；不宣称所有 Android 身份语义完整 |
| Service / Receiver / Activity 次级进程调度 | 待开发 | 不宣称完整组件多进程支持 |
| isolatedProcess 独立 UID 隔离 | 不支持 | 未实现真实独立 UID 前保持 unsupported |

## Native ELF 与 ABI 目录一致性

除读取 ELF machine 外，检查器还会交叉核对 native 文件所在的 `lib/<abi>/` 目录、ELF machine 映射、ELF32/ELF64 class 和 Android ABI 所要求的小端字节序。目录与 ELF 不匹配、未知 machine 和 class/endianness 异常分别报告，避免只凭 ZIP 目录名称推断实际架构。

## AXML String Pool 严格校验

AXML UTF-8/UTF-16 string pool 校验 header、offset table、字符串数据区边界、长度前缀、编码长度与 NUL 终止符；畸形编码统一转换为可定位的 AxmlError。Typed attribute 的 value header、raw string index 和 typed string index 也执行边界校验，避免异常输入被静默降级。

## resources.arsc 默认配置解析边界

Manifest 资源引用只使用明确的默认配置字符串值。若资源表仅包含 locale/density/night-mode 等非默认配置，不会将其中任意一个值猜测为默认值；引用保持 unresolved 并在兼容性报告中显示，等待真实配置选择能力补齐。

## resources.arsc 稀疏资源条目

资源表字符串解析支持 dense、sparse 与 offset16 三种 type entry offset 布局，并对互斥标志、偏移表边界和 entry 范围执行 fail-closed 校验。复杂 bag、非字符串资源及非默认配置选择仍保留为明确限制；无法解析的 Manifest 资源引用不会被猜测替代。

## Manifest Split 诊断

Manifest 报告区分 base、feature、configuration 和 unknown split，提取 `configForSplit` 与 `uses-split` 依赖。输入为非 base split APK 时会产生 `split_apk_requires_set` 提醒；单个 APK 的元数据不能证明完整 split 集合、ABI split 或资源依赖已经齐全。

## APK ZIP / DEX 结构诊断

静态检查只将 APK 根目录中的 `classes.dex`、`classes2.dex` 等标准 multidex 成员计入 DEX 数量；会报告重复 ZIP 成员、绝对路径/父目录穿越/反斜杠/盘符路径，以及不符合 `lib/<known-abi>/<filename>.so` 结构的 native 路径。重复 native 路径不会被任意选取进入依赖图。该检查不解压成员到宿主文件系统，也不代替对 split APK 集合的完整检查。

## 主机 ARM64 静态诊断

使用 `apksimx-host-check --pretty` 查看宿主候选环境。报告分别记录 binfmt_misc 目录可列出状态、全局开关（`binfmt_misc_status`）和单条 ARM64 注册的启用状态。只有全局及单条开关均启用且解释器路径为绝对路径时，才会报告未验证的 binfmt 候选；全局状态缺失、无法读取或格式异常时，不推断自动执行能力。QEMU 命令存在也仅代表显式执行候选，不证明 JNI 或原生库兼容。

## 文档导航

- [总体路线图](docs/ROADMAP.md)
- [系统架构与技术决策](docs/ARCHITECTURE.md)
- [酷狗兼容性基线](docs/compatibility/kugou-baseline.md)
- [兼容性测试与验收标准](docs/TESTING.md)
- [开发规范](CONTRIBUTING.md)
- [技术决策记录](docs/decisions/README.md)

## 研发阶段

| 阶段 | 目标 | 状态 |
|---|---|---|
| P0 | 仓库基线、上游审查、可复现测试夹具 | 部分完成；目标主机镜像 digest 与运行日志待采集 |
| P1 | Context / Framework / Java API 兼容 | 部分验证；基础 Context 目录测试通过，酷狗现场 NPE 尚未复现 |
| P2 | 组件注册、Provider 与多进程能力 | 次级 JVM、Provider 启动和基础 ContentResolver 路由已通过双架构 CI；完整 IPC / 组件生命周期仍待开发 |
| P3 | Native ABI 路线验证（ARM64 / x86_64） | ELF 依赖/符号分析完成；ARM64 APK 在 x86_64 上执行尚未验证 |
| P4 | MMKV / Tinker / WebView / 媒体专项 | 待进行真实 APK 专项验证 |
| P5 | 酷狗端到端验收与稳定性 | 待进行 |

## 上游与许可证

APKSIMX 的研发基于对公开 APKSIM 项目的兼容性研究。上游项目： https://github.com/aglose/apksim 。在引入、修改或分发上游代码前，必须逐文件核验许可证、NOTICE、第三方依赖及商标要求；保留 Apache-2.0 要求的版权和修改声明。APKSIMX 不代表上游官方项目，也不暗示获得上游背书。

## 当前状态

当前仓库已包含 APKSIM 上游源码快照（具体 commit 见 `vendor/upstream-apksim/UPSTREAM_COMMIT`）、运行时构建入口和静态兼容性工具。已通过的 QEMU / CI 测试只证明对应测试用例通过，不代表酷狗 APK 已可运行。当前尚未验证 ARM64 Native 库在 x86_64 宿主上的真实执行，也未完成 Android 多进程的全部 IPC、安全和组件生命周期语义。
