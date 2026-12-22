# 技术决策记录（ADR）

重要架构决策以独立 ADR 文件记录，状态使用 Proposed / Accepted / Rejected / Superseded。

建议命名：`NNNN-short-title.md`。

每份 ADR 包含：
- 背景与问题；
- 决策驱动因素；
- 候选方案；
- 决策与理由；
- 影响、风险和回滚；
- 验证证据。

首批待决策：
1. APKSIM 上游集成方式：直接 fork、补丁层或适配器。
2. Linux x86_64 下 ARM64 Native ABI 的支持路线。
3. 多进程组件模型。
4. Docker 安全隔离与运行权限。
