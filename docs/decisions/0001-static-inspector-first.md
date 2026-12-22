# ADR 0001：先建立静态 APK 检查器

- 状态：Accepted
- 日期：2026-12-22

## 背景

当前首个验收样本酷狗 APK 只有 arm64-v8a 原生库，而服务器宿主为 x86_64。运行兼容问题同时涉及 ABI、Android Framework、组件进程模型和系统服务。直接改动模拟器内核会在根因未确定时扩大风险。

## 决策

先实现一个仅依赖 Python 标准库的静态预检工具，读取 APK ZIP、DEX 条目和 ELF 头，识别 ABI、MMKV/Tinker 文件并输出机器可读风险报告。此工具明确不判断完整运行兼容性。

## 后续

在其基础上逐步加入 Manifest 解码、ELF DT_NEEDED / 符号分析和运行时诊断。Native ABI 执行方案另设 ADR，必须先完成最小 JNI PoC。
