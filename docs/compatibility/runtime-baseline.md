# APKSIM 运行基线采集

本脚本采集一次可复现的 APKSIM 静态兼容检查所需的环境信息。它不会修改 APK，不会上传 APK，也不会把 APK 二进制写入仓库。

## 运行

先确保本机已经拉取目标镜像：

```bash
docker pull ghcr.io/aglose/apksim:0.102.0
```

然后在 APKSIMX 仓库根目录执行：

```bash
bash scripts/capture_runtime_baseline.sh /opt/apksim/apps/kugou.apk > kugou-runtime-baseline.txt 2>&1
```

如需检查其他镜像 tag：

```bash
APKSIM_IMAGE=ghcr.io/aglose/apksim:0.102.0 \
  bash scripts/capture_runtime_baseline.sh /opt/apksim/apps/kugou.apk \
  > kugou-runtime-baseline.txt 2>&1
```

## 采集内容

- APK 文件名及 SHA-256；
- Docker image ID、registry RepoDigest、容器 OS/Architecture；
- 宿主 kernel、CPU 架构和 Docker client/server 版本；
- APKSIM `--version`（如果该镜像入口支持）；
- 使用同一 image ID 执行的 `compat --json` 静态报告。

脚本要求镜像具有 registry RepoDigest；如果本地镜像没有 digest，会停止并提示重新拉取发布镜像。报告中的 digest 可作为后续复现的镜像身份依据。运行时应优先使用 `repository@sha256:...` 形式固定镜像，而不是仅使用浮动 tag。

## 安全与边界

- APK 通过只读 bind mount 暴露给容器；脚本不上传或复制 APK。
- 输出文件可能包含本地 APK 文件名、路径片段、环境版本和兼容性信息；分享前请自行检查并脱敏。
- 此脚本只复现静态 compat 检查，不会启动 APK，也不会生成缺失的启动堆栈。
- 它不采集密码、Cookie、Token、验证码或应用私有数据。
- 如果需要定位启动崩溃，必须另行提供同一镜像下的运行日志和完整异常堆栈。
