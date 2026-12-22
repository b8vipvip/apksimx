# APKSIMX 研发路线图

## 目标与范围

首要目标是在 Linux x86_64 Docker 环境中，针对真实 APK 的运行兼容性建立分层诊断和增强能力。酷狗音乐（包名 `com.kugou.android`）作为首个验收样本。兼容性按能力分层，不以“安装成功”作为完成标准。

## 里程碑

### M0 — 基线与上游审查（当前）

- [x] 记录酷狗 APK SHA-256、ABI、DEX、Native 库和 APKSIM 0.102.0 检测结果。
- [x] 固定 APKSIM 上游源码快照 commit：`d628b11dd0fa3110629b6c25c3abf79fdf2ea90d`，并核对 `v0.102.0` tag 指向的 commit。
- [ ] 固化目标运行镜像 RepoDigest、启动参数和宿主环境（PR #35 已提供采集脚本，仍待目标 Linux 主机执行）。
- [ ] 获取完整启动日志、崩溃栈、缺失类/方法、native linker 错误。
- [ ] 对上游代码结构、扩展点、许可证、依赖和构建流程做审查。
- [ ] 建立不含 APK 二进制的可公开回归测试夹具；私有 APK 仅在授权环境保存。

**退出条件：** 任意开发者可以按文档复现当前报告与启动失败。

### M1 — Java / Framework / Context 基础兼容

- 修复 Application / Context 初始化时序与目录提供逻辑。
- 验证 `getFilesDir()`、`getCacheDir()`、`getExternalFilesDir()`、`getExternalCacheDir()` 的生命周期、权限和路径语义。
- 对 `org.apache.http.*` 等缺失类型先确认调用来源、Android API 版本与依赖边界，再选择兼容库、类映射或明确失败。
- 将 Framework API 缺失从“默认返回值”升级为可审计的能力矩阵。
- 建立类加载、方法解析、权限授予和异常报告测试。

**退出条件：** Context/文件系统/Java API 测试通过；酷狗启动阶段不再因已修复问题失败。

### M2 — Android 组件模型

- 解析 Manifest 中 `android:process`、Provider、Service、Receiver、Activity 声明。
- 先实现组件注册、启动顺序、生命周期和进程归属的可观测性。
- 评估真实多进程、进程代理或受限单进程兼容三种路线。
- Provider authority 冲突、初始化顺序、跨进程调用、Binder 语义必须有测试。
- 不允许把不同进程简单合并后宣称语义等价。

**退出条件：** 多进程组件测试明确通过或明确标记不支持；崩溃和组件漏启动可定位。

### M3 — Native ABI 可行性验证（关键技术门）

- 对 APK 所有 ELF 文件提取架构、依赖、符号、页对齐和动态链接信息。
- 确认当前 APKSIM 容器是否有可用的 ARM64 执行/翻译层；若无，分别评估：
  1. 在 x86_64 上运行 ARM64 用户态二进制的动态翻译；
  2. 在 ARM64 Linux 主机运行原生 ARM64 库；
  3. 获得供应方提供的 x86_64/universal APK；
  4. 以兼容实现替换可替换的独立 native 组件。
- 用最小 ELF + JNI + MMKV 样例验证，不直接对整包做盲目修改。
- 评估性能、系统调用、线程、信号、TLS、文件映射、JNI 和许可证风险。

**退出条件：** 有可复现 PoC、性能数据和明确的支持矩阵。没有 PoC 前不承诺 ARM64 -> x86_64 可用。

### M4 — Native 组件专项

- MMKV：初始化、读写、加密模式（如适用）、多进程锁、崩溃恢复。
- Tinker：补丁校验、加载时序、ClassLoader、native library patch 行为。
- WebView：判断是否有真实 Chromium/WebView 实现；空白 Robolectric stand-in 不算支持。
- 音频：MediaCodec/AudioTrack/MediaPlayer、音频焦点、输出设备与后台播放。
- Cronet：记录与回放能力、TLS 和 native 网络路径边界。

**退出条件：** 每项能力独立标记 supported / partial / unsupported，并附自动化测试。

### M5 — 酷狗端到端验收

按阶段验证：
1. APK 解析、Application 初始化和首屏。
2. 主页、资源加载、WebView 页面。
3. 登录界面展示（不自动处理账号凭据）。
4. 搜索与列表加载。
5. 播放器初始化、解码和真实音频输出。
6. 后台播放、暂停/恢复、进程与生命周期稳定性。

登录、验证码、付费、DRM、版权内容与服务端访问控制不得绕过；测试由用户在授权账户和合法内容范围内手动完成。

**退出条件：** 连续冷启动/热启动、页面流程、音频输出和稳定性报告均通过。

## 批次执行规则

- 小任务可连续开发 3–5 项，再统一等待 CI。
- 相互依赖的任务放在同一开发批次；独立功能使用独立 PR。
- CI 失败时在当前批次修复并重跑。
- CI 通过且保护规则满足后合并；每批统一更新 Issue，记录代码、PR、CI、合并提交及实机验收。
- 涉及架构决策、ABI 运行时、数据/安全边界或真实设备验证时，先记录决策和验收方案。
- 不只更新 Issue：每个可执行修复任务必须有实际代码、测试和 PR。
