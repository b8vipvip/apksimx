# 系统架构与技术方案

## 1. 设计约束

APKSIM 是轻量 Android 应用模拟/运行环境，不等价于完整 Android OS。APKSIMX 采用“能力分层、逐项验证”的策略：保留上游可用路径，在明确扩展点增强，不通过返回空值或伪造成功掩盖缺失能力。

## 2. 分层结构（目标架构）

```text
APK / Split APK
   |
   v
[APK Inspector]
  manifest / dex / ELF / resources / ABI / permissions
   |
   v
[Compatibility Planner]
  findings -> severity -> required capability -> actionable report
   |
   v
[APKSIM Adapter Layer]
  CLI / Docker / environment / launch lifecycle
   |
   +--> [Android Compatibility Layer]
   |      Context, storage, permissions, framework APIs
   |
   +--> [Component Runtime]
   |      Activity, Service, Receiver, Provider, process model
   |
   +--> [Native Runtime Boundary]
   |      ELF loader, ABI detection, JNI, syscall boundary
   |
   +--> [System Service Adapters]
          WebView, media, camera, BLE, biometrics, network
   |
   v
[Observability & Test Harness]
  structured logs / traces / compatibility tests / E2E reports
```

以上是目标边界，不表示这些模块已经存在。实际模块应在上游源码审查后映射到真实目录与接口。

## 3. APK 检查器

输入：APK、APKS/APKM/XAPK 或 split APK 集合。

检查项：
- Manifest：package、min/target SDK、组件、权限、process、provider authorities、features。
- DEX：类/方法引用、动态加载线索、反射风险；不得仅凭静态扫描推断运行时一定调用。
- ELF：每个 `.so` 的 ELF class、e_machine、ABI、DT_NEEDED、符号版本、RPATH/RUNPATH、页对齐。
- 资源：ABI split、密度/语言 split、动态 feature。
- 风险分级：blocker / likely blocker / partial / informational；每项给出证据、影响、建议和置信度。

## 4. Android Context 与存储

Context 相关目录必须在 Application attach/create 前按 package/user/session 建立，并保证：
- 路径稳定、可写、权限隔离；
- app-specific external dir 不存在时返回符合 Android 约定的 null/错误，而不是随意返回宿主目录；
- 生命周期清理不误删持久数据；
- 多实例/多用户路径不冲突；
- 日志不泄露凭据和用户内容。

## 5. 组件与进程

Manifest 中声明的进程是运行语义的一部分。不同进程可能具有独立静态变量、Application 生命周期、Provider 初始化、Binder identity 和崩溃边界。

实现路线必须通过原型比较：
- A. 真正 OS 进程 + IPC；
- B. 进程代理/独立 ClassLoader（仅能覆盖部分语义）；
- C. 单进程降级并显式报告不兼容。

不可把 B/C 描述成完整 Android 多进程。Provider 需要 authority 注册、创建顺序、onCreate、CRUD、权限和跨进程行为测试。

### 5.1 Manifest 进程执行计划

静态检查输出 `process_execution_plan`，将应用主进程、次级进程、组件归属和 isolated-process 要求整理为结构化计划。计划中的 `launch_status` 只表示当前运行时能力边界：主进程可进入现有启动路径，次级进程与 isolated process 在独立执行器实现前均标记为 unsupported。该计划不启动 JVM、不模拟 Binder，也不改变 Android UID/PID。

`android:isolatedProcess="true"` 即使没有显式的第二个 `android:process` 名称，也需要单独的隔离身份与进程环境；因此不能仅通过统计 processName 数量来判断 APK 是否可在单进程运行时完整兼容。

后续进程执行器应消费该计划，而不是再次解析原始 Manifest。只有在真实独立 PID、每进程 Application/Provider 生命周期、UID/权限边界、Binder IPC 和进程死亡恢复均有自动化证据后，才能把相应能力从 unsupported 提升。

## 6. Native ABI 决策门

酷狗 APK 当前只有 `arm64-v8a` 原生库，而宿主是 `x86_64`。Java 层兼容无法解决 ELF 指令集不匹配。

候选路径：
- ARM64 Linux 主机原生运行：最直接的基准路线，需验证 APKSIM 自身是否支持该 host。
- x86_64 动态二进制翻译：必须验证指令集、Linux syscall、信号、线程、TLS、JNI、mmap、动态链接器与性能。
- x86_64/universal APK：若官方合法提供，优先使用原生 ABI。
- 独立组件替代：仅适用于接口稳定、可替换且不涉及完整应用私有逻辑的组件。

不把 Android NDK 交叉编译、QEMU 用户态翻译、Box64 或其他方案视为天然兼容；每条路线必须有最小 JNI PoC 和完整证据。不要把 ARM64 `.so` 重命名为 x86_64。

## 7. 可观测性

每次运行生成 session id，记录：
- APK hash、APKSIM 上游版本/commit、镜像 digest、host kernel/arch；
- APK manifest 与 ELF 检查摘要；
- 组件启动/停止、进程归属、ClassLoader、JNI load、native linker 错误；
- Context 路径、权限决策（不记录文件内容）；
- 崩溃堆栈、超时和资源指标。

日志默认脱敏，不收集密码、验证码、Cookie、Token、私人消息或音频内容。

## 8. 安全边界

- 不绕过登录、验证码、付费、DRM、证书校验或服务端访问控制。
- 不注入或导出用户凭据。
- APK 样本仅用于授权测试；不将商业 APK 或其资源提交到公开仓库。
- 对动态加载和未知 native code 按不可信代码处理，使用隔离容器、非特权用户和资源限制。
