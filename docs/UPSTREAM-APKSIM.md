# 上游 APKSIM 源码集成说明

## 来源与许可

- 上游仓库：https://github.com/aglose/apksim
- 当前快照提交：见 `vendor/upstream-apksim/UPSTREAM_COMMIT`
- 上游许可：Apache License 2.0
- 版权、NOTICE、第三方依赖声明保存在 `vendor/upstream-apksim/LICENSE`、`NOTICE`、`THIRD-PARTY-NOTICES.md`。

APKSIMX 将上游作为 vendored source 纳入本仓库，后续适配提交在 APKSIMX 自有分支和 PR 中维护。更新上游快照通过 `.github/workflows/vendor-upstream-apksim.yml` 和 `scripts/vendor-upstream-apksim.sh` 执行；不得覆盖或删除上游许可证与第三方声明。

## 目录边界

- `vendor/upstream-apksim/`：上游 APKSIM 源码、构建文件、文档、脚本、资源和测试应用源码。
- `apksimx/`：APKSIMX 自有 Python 静态分析与诊断工具。
- `docs/`：APKSIMX 的架构决策、适配记录和验收报告。

为避免把 APK 测试样本和构建产物作为源码分发，本仓库不纳入上游测试 APK、APKS/XAPK、已编译 class/DEX/so 等二进制产物；保留测试应用源码和 Linux Docker 构建需要的媒体夹具。

## Linux 与 ABI 边界

上游提供 Linux amd64 与 arm64 Docker 构建路线，但两种镜像分别面向对应宿主 CPU，APK 的 Native ABI 也必须与运行时宿主 ABI 匹配。因此：

- x86_64 主机 + APK 内含 x86_64 Native 库：属于上游原生支持路线。
- ARM64 主机 + APK 内含 arm64-v8a Native 库：属于上游原生支持路线。
- x86_64 主机 + 仅 arm64-v8a Native 库：不能据此认定兼容；必须另行验证 ARM64 用户态仿真/动态翻译或 ARM64 主机方案。

首个真实样本酷狗音乐仅包含 arm64-v8a Native 库。APKSIMX 不会将静态 ABI 检测通过等同于应用可运行。后续必须用真实运行日志、JNI 加载结果、媒体播放和稳定性测试验收。

## 当前验收边界

- 上游源码快照及许可文件已纳入仓库。
- APKSIMX Python 静态分析测试通过。
- 尚未完成 APKSIM 上游 Java runtime、Linux native build、Docker 镜像的本仓库端到端构建。
- 尚未证明 arm64-v8a 酷狗 APK 能在 x86_64 服务器运行。
