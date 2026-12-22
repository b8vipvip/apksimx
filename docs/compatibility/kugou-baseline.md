# 酷狗音乐 APK 兼容性基线

## 样本信息

| 项目 | 值 |
|---|---|
| 包名 | `com.kugou.android` |
| APK SHA-256 | `aacc76d9161669ba84f76afa5d31b62855921dbfc1fab97c760fe2b870f90ae0` |
| 文件大小 | 144 MiB（终端 ls 输出） |
| APKSIM 镜像 | `ghcr.io/aglose/apksim:0.102.0` |
| 宿主 | Linux x86_64 |
| minSdk / targetSdk | 22 / 30 |
| DEX 数量 | 24 |
| Native .so 数量 | 81 |
| APK ABI | 仅 `arm64-v8a` |
| MMKV | `lib/arm64-v8a/libmmkv.so`，483,120 bytes |

APK 文件本身不应提交到本仓库。测试者需自行准备合法样本，并核对 SHA-256。

## 上游源码与容器版本对应关系\n\n- 仓库内 `vendor/upstream-apksim/UPSTREAM_COMMIT` 固定为 `d628b11dd0fa3110629b6c25c3abf79fdf2ea90d`（上游仓库 `aglose/apksim`）。\n- 上游 `v0.102.0` tag 对应 commit：`ac17fe7c66515e0b2d026cf5d347b587177510de`。\n- 两者不是同一个 commit：仓库内源码快照比 `v0.102.0` tag 更新。\n- 因此，`ghcr.io/aglose/apksim:0.102.0` 只能代表原始基线容器 tag，不能直接声称与仓库当前 vendored 源码完全一致。必须采集目标主机实际 RepoDigest，并在后续从固定源码构建自有镜像，才能建立一一对应的运行基线。\n\n## 已执行检查

```bash
unzip -Z1 /opt/apksim/apps/kugou.apk | grep '^lib/' | cut -d/ -f2 | sort -u
unzip -Z1 /opt/apksim/apps/kugou.apk | grep '^lib/.*\.so$' | wc -l
docker run --rm -v /opt/apksim/apps:/apps:ro \
  ghcr.io/aglose/apksim:0.102.0 compat --json /apps/kugou.apk
```

报告摘要：
- ABI：`arm64-v8a`；无 `x86_64` libraries，工具标记 likely blocker。
- BiometricPrompt / FingerprintManager：partial。
- BLE：partial。
- Camera2 / CameraX：partial；Camera legacy 不模拟。
- Cronet：native Cronet 流量绕过网络记录/回放。
- Framework：37 个 native references 返回默认值。
- Manifest：103 个声明 `android:process` 的组件被合并到单进程；21 个独立进程 Provider 不创建。
- WebView：Robolectric stand-in，页面空白。
- DEX：可读取 24 个 DEX 文件。

## 重要解读

1. **ABI 是首要技术门。** 在 x86_64 宿主上运行仅含 ARM64 native library 的 APK，必须证明存在可工作的 ARM64 用户态翻译或切换到 ARM64 host；补 Java API 不会解决 CPU 指令集问题。
2. **多进程与 Provider 是独立阻塞层。** 即使 native code 可加载，组件生命周期和 IPC 语义仍可能导致应用初始化失败。
3. **MMKV 文件存在不代表 MMKV 可加载。** 必须记录 linker 错误、JNI_OnLoad 结果、初始化参数和实际读写结果。
4. **Framework 默认值会造成假成功。** 需要把被调用的 API 和结果与真实行为逐一核对。
5. **兼容报告不等于启动日志。** 目前本仓库记录的是静态兼容结果；具体运行时异常（例如缺失类、Context 目录为空）需要原始日志和堆栈进一步定位，不能仅凭报告推断根因。

## 下一轮需补充的证据

- [ ] `apksim --version`、目标主机镜像 RepoDigest、完整启动命令。
- [ ] 从进程启动到失败的完整日志（脱敏）。
- [ ] `BasicNameValuePair` 缺失类的完整堆栈和调用者。
- [ ] `getExternalFilesDir()` 返回 null 的调用栈、Context 生命周期和容器挂载信息。
- [ ] 所有 ELF 文件的架构/DT_NEEDED/符号检查结果。
- [ ] 若可用，使用 ARM64 host 对同一 APK 运行 APKSIM 的对照结果。

## 验收状态

当前：**静态检查完成；运行兼容未通过；根因仍需分层复现。**
