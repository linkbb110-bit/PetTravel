# PET-AI-004 实施计划

基线 a21485e。使用独立 worktree，复用 /api/** JWT 动态鉴权及现有 OpenAI 兼容聊天传输。

- [x] 新 worktree 基线 172 项通过，含 Docker MySQL/Redis 4 项。
- [x] HTTP 合约 RED 共 15 项，其中 14 项断言失败。覆盖 JWT、输入、真实分块/向量存储配合合成 Embedding、重复导入、更新/删除、渲染白名单与异常。
- [x] Markdown/TXT 的 JSON 头部登记 ID、标题、发布方、来源 URL、版本、日期。读取时清洗、TokenTextSplitter 分块并赋稳定 ID。按有界内容快照刷新内存索引，失败时拒用旧资料。
- [x] 同一 EmbeddingModel 负责索引和查询，检查维度、有限数值及非零向量。使用 BOM 管理的 spring-ai-vector-store。通过额外 RED 复现逐片段调用，改批量后 GREEN。真实 Spring AI HTTP 适配使用本机协议替身验证。
- [x] 显式检索并组装独立数据消息。比较两个 Advisor 后，MVP 选用直接 SearchRequest + ChatClient。模型排序片段 ID，服务端从本次上下文渲染原文和来源。
- [x] 独立评审与修复复核。Unicode 保真测试先 RED 后 GREEN。最终 clean test 196 项通过，0 失败、错误和跳过。Surefire 逐项保留原 172 项，新增 24 项。独立分支保留。
- [x] 文档覆盖真实与合成资料、部署更新删除、接口、调用链、限制和真实联调状态。
