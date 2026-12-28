# 测试与验收标准

## 测试分层

### 1. 静态 APK 检查
- APK hash 可复现。
- DEX 只统计根目录标准 multidex 文件名；重复 ZIP 成员、危险路径和异常 native 路径必须明确报告。
- AXML UTF-8/UTF-16 string pool 的长度前缀、编码长度、NUL 终止符和 offset 边界必须 fail-closed；typed attribute string index 必须在池内。
- resources.arsc dense/sparse/offset16 offset tables 均需覆盖，冲突标志与越界必须 fail-closed；仅有非默认配置时不得猜测为默认资源值。
- 重复 native 路径不得任意选择一个副本进入依赖图。
- Native ELF machine 必须与 ABI 目录一致；ELF class、字节序和未知 machine 必须单独报告。
- Manifest、DEX、ELF、ABI、依赖库清单完整。
- 对每个 finding 提供证据与风险级别。
- 对 split APK 提取 feature/configuration 关系及 uses-split 依赖；单个 split 输入必须提示完整集合待核对。

### 2. 单元与契约测试
- Context 目录创建、可写性、生命周期、权限与隔离；验证 files/cache/codeCache/noBackup 与 externalFiles/externalCache 的包级隔离、稳定性和 StorageManager UUID。
- Framework API 明确区分 supported / partial / unsupported。
- Manifest 组件解析与注册。
- Provider authority、初始化顺序和权限。
- ELF PT_LOAD/PT_DYNAMIC 文件边界、filesz/memsz、alignment 同余和 DT_NULL 终止符必须有负向回归测试。
- ELF metadata 解析与架构判定。
- 所有异常都包含 session id 与可定位堆栈。

### 3. 集成测试
- 最小 Java APK。
- 最小 JNI APK（x86_64 与 arm64 分开）。
- MMKV 最小读写样例。
- 多进程 Activity/Service/Provider/Binder 样例。
- WebView 页面加载样例。
- MediaCodec/AudioTrack 最小音频样例。

### 4. 酷狗端到端
按阶段执行并保存脱敏日志：
- APK 解析完成；
- Application 创建完成；
- Launcher Activity 创建并显示首帧；
- 主页关键资源加载；
- 搜索请求与结果列表；
- 播放器创建、解码、输出音频；
- 暂停/恢复、后台播放、冷启动和热启动。

## 验收门槛

- 不允许用静态 compat 输出代替运行测试。
- 不允许仅以进程未崩溃判定成功。
- 每个 partial 必须说明可用范围和失败边界。
- 端到端用例至少连续冷启动 10 次、热启动 10 次；记录成功率、首帧时间、内存峰值和崩溃。
- 音频输出必须通过可观察的输出设备或录制回环验证；仅显示播放进度不算通过。
- 真实 Android 设备或官方模拟器仍作为行为对照；APKSIMX 不替代发布前设备验收。

## CI 质量门

每个 PR 至少：
- 格式/静态检查；
- 单元测试；
- 关键集成测试；
- Docker 构建（如本批次触及镜像）；
- 安全扫描与依赖许可证检查。

架构级 PR 必须附 ADR、基准和回滚方案。无法在 GitHub Actions 复现的真实主机验收标记为 pending，不得标成 passed。
