# ARM64 宿主执行能力静态诊断

针对只包含 `arm64-v8a` 的 APK，先确认 Linux 宿主是否存在 ARM64 执行候选路径，再进行独立 PoC。**静态发现 QEMU 或 binfmt_misc 记录，不代表能运行 APK、能加载 JNI 库，或已支持酷狗音乐。**

## 执行

```bash
python -m apksimx.host_capabilities --pretty
# 安装后也可运行
apksimx-host-check --pretty
```

结果为 JSON，字段包括宿主 CPU 架构、binfmt_misc 的 ARM64 注册项（含 enabled 与 flags）、PATH 可见的 `qemu-aarch64`、候选执行路径、验证等级。

| arm64_execution_candidate | 含义 |
| --- | --- |
| native-arm64-host | 检测到 ARM64 宿主 CPU；仍需验证目标 Android/Bionic ABI 与 JNI |
| binfmt-arm64-registered-unverified | 检测到已启用的 ARM64 binfmt_misc 解释器；未验证能执行 ELF |
| qemu-command-present-unverified | 仅发现 QEMU 命令，未发现可用注册；需显式验证其 ELF 执行 |
| no-arm64-execution-path-detected | 目前未发现上述候选；不能据此断言绝对不存在其他虚拟化方案 |

`arm64_execution_verified` 与 `arm64_jni_in_x86_64_jvm_verified` **始终为 false**，直到后续有独立端到端测试证明。即便系统注册 binfmt_misc，也不能将 arm64-v8a 的 `.so` 直接交给 x86_64 JVM 的 `dlopen()`。后者还需要专门的 ABI/JNI 桥接，涉及线程、TLS、信号、系统调用、Bionic、地址空间和性能。

## 下一阶段验收

1. 在合法授权环境中使用独立编译的最小 ARM64 ELF 验证执行和退出码，记录解释器、动态加载器和运行耗时。
2. 在真实 ARM64 主机或者经验证可工作的用户态翻译环境验证最小 JNI + MMKV 初始化、读写、重启恢复。
3. 对实际目标 APK 的 ELF 静态依赖和符号版本做交叉验证；保持目标 APK 不入仓库，不上传凭据。
4. 独立记录内存、延迟、正确性和失败边界；完成前标记 **unsupported / unverified**，不承诺 ARM64 APK 可直接在 x86_64 JVM 运行。

关联 Issue #3。