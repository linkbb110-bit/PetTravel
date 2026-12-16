# PET-AI-006 模型接入与验收记录

开发基线为 PET-009 的 `b4bc22d`，交付分支为 `codex/pet-ai-006-provider-acceptance`。复用 Java 17、Spring Boot 3.5.16、Spring AI 1.1.8、现有预约数据和 SimpleVectorStore。

## 结论与验收范围

| 范围 | 状态 |
| --- | --- |
| A · 配置与协议准备 | 核对官方协议和当前 Spring AI 调用链，补齐 Embedding 批次限制，提供隔离评测配置 |
| B · 真实 Chat | 厂商凭据和费用授权待配置。普通推荐、预算白名单和非法 ID 降级已通过本机端到端演练 |
| C · 真实 Tool Calling | 隔离应用的工具协议、参数拒绝和宠物归属校验通过。模型自主工具选择、参数准确率和响应耗时待实测 |
| D · 真实 Embedding / RAG | 合成向量索引在真实应用中构建并用于问答，批次限制和恢复保留回归覆盖。真实语义召回和引用质量待实测 |
| E · 评测与观测 | 保留 27 条确定性中文评测，新增 20 条已完成本机演练的真实模型评测案例。实际模型指标、费用和人工评分待执行 |

### 建议配置的模型

| 用途 | 模型 | 确认的协议能力 |
| --- | --- | --- |
| Chat | 阿里云百炼华北2（北京） `qwen-plus-2025-12-01` | 非流式 Chat Completions、Function Calling、结构化输出。回环计量器在发出评测请求时显式设定非思考模式，应用端仍做 JSON 形状和业务白名单校验。 |
| Embedding | 同地域 `text-embedding-v4` | 向量接口支持中文、OpenAI 兼容的浮点向量、默认 1024 维、单批最多 10 条且单条最多 8192 Token。 |

模型能力来自厂商文档，服务可用性、账户权限和实际响应还需按对应业务空间测试。已有应用支持 Chat 与 Embedding 使用不同地址。地址不同需要独立 Embedding 密钥。 [百炼 Chat 接口](https://help.aliyun.com/zh/model-studio/qwen-api-via-openai-chat-completions/) · [指定 Chat 快照及地域](https://help.aliyun.com/zh/model-studio/qwen-plus) · [工具调用协议](https://help.aliyun.com/zh/model-studio/qwen-function-calling) · [Embedding 接口](https://help.aliyun.com/zh/model-studio/text-embedding-synchronous-api/)

### A 阶段代码核对

| 项目 | 现有实现与本次验证 |
| --- | --- |
| ChatClient 和 ChatModel | `AiModelConfiguration.createModel` 构造 `OpenAiApi` 和 `OpenAiChatModel`。普通推荐、工具推荐、知识问答各自使用 `ChatClient.create`。现有模型请求输出上限为 256 Token。 |
| Prompt | 推荐用系统消息声明领域与 JSON 结构，再以独立用户消息传入 JSON。场次和历史路线使用不同的输出结构。知识问答让模型选择原文片段 ID，由 Java 组装引用和文本。 |
| Tool Calling | 仅工具入口注册两个 `@Tool` 回调。Spring AI 自动执行关闭，业务用 `DefaultToolCallingManager` 明确派发，`AiToolSession` 传递服务端身份与预算。 |
| RAG / 完整索引 | `KnowledgeCorpus` 读取来源元数据与内容，切分中保留文档 ID、版本、段落号。计算语料、切分版本、模型地址/标识及维度指纹。串行单飞构建，已验证批次续建，缓存通过完整校验后恢复，只有完整快照对外发布。 |
| 检索和限时 | `InMemoryKnowledgeRetriever.retrieve` 用 Top 4 和默认余弦相似度阈值 0.65。应用默认连接 2 秒、读取 8 秒、总体 10 秒。现有 HTTP 客户端拒绝重定向，模型配置为单次尝试，超时、错误、无合法输出走业务降级。 |
| 观测 | `AiMetrics` 记录 Chat、Embedding、检索、索引及工具计时，提供商回传用量才增加 Token 计数，另外记录业务结果、降级以及检索命中数量。既有日志记录阶段、模型标识、时间和用量。 |
| 批次兼容修复 | 旧构建每批 16 条，对模拟的 10 条限制真实触发 RED。新增 `PETTRAVEL_AI_KNOWLEDGE_EMBEDDING_BATCH_SIZE`，默认仍为 16，百炼配置为 10。离线测试用 21 段校验索引按 10、10、1 调用，查询另发送 1 条。 |

源码入口见 [模型配置](../src/main/java/com/nfu/pettravel/ai/AiModelConfiguration.java) · [工具服务](../src/main/java/com/nfu/pettravel/ai/AiToolRecommendationService.java) · [知识检索](../src/main/java/com/nfu/pettravel/ai/knowledge/InMemoryKnowledgeRetriever.java) · [指标](../src/main/java/com/nfu/pettravel/ai/AiMetrics.java)。

### 费用方案与授权条件

建议授权 **一次人民币 ¥2 的隔离验收**。48 次 Chat、24 次 Embedding 为进程硬计数上限，计入失败或超时后可能已经发往服务商的请求。Chat 规划输入 20,000、输出 256 Token 每次，Embedding 规划输入 12,000 Token 每次。北京区非思考 Chat 输入 ¥0.8、输出 ¥2，每百万 Token 计价。Embedding 输入 ¥0.5/百万 Token。计划估算为 `(48×20000×0.8 + 48×256×2 + 24×12000×0.5) / 1000000 = ¥0.936576`。

脚本以 UTF-8 请求字节数加协议预留进行输入规划筛选，计费以渠道分词和账单为准。额度、15 分钟窗口、输出限制、单次网络尝试和探测失败停止用来控制测试规模。渠道未回传用量的请求单列，观测金额不视为完整账单。申请额度覆盖计划估算与差异余量，正式执行前核对业务空间当前价与可用额度。 [Chat 牌价](https://help.aliyun.com/zh/model-studio/qwen-plus) · [Embedding 牌价](https://help.aliyun.com/zh/model-studio/text-embedding-synchronous-api/)

### 架构

```mermaid
flowchart LR
    H[本人 JWT 请求] --> J[动态鉴权与业务范围]
    J --> A[推荐 / 工具推荐 / 知识问答]
    A --> S[Spring AI ChatClient]
    A --> T[只读工具与候选查询]
    A --> R[SimpleVectorStore]
    R --> E[EmbeddingModel]
    S --> G[显式评测时的回环计量器]
    E --> G
    G --> P[百炼北京区兼容接口]
    T --> B[服务端预算与场次校验]
    A --> B
```

正常应用保持统一模型配置，回环计量器只用于受控评测，限制外调地址、模型、调用数和每次请求大小。默认的 `--plan` 只读数据集。最终传给厂商的评测内容由合成账户、合成路线和公开知识语料组成。

### Tool Calling 调用链

1. JWT 拦截器取得当前用户。推荐服务先核对宠物归属及疫苗资格，再生成请求预算内的候选。
2. 使用 `ToolCallbacks.from` 仅注册 `getMyPetInfo` 和 `searchAvailableRoutes`。模型能提供宠物 ID 或预算字符串，服务端根据自己的上下文重新核对。
3. 最多 3 轮模型响应和 4 次工具执行。参数、调用 ID、工具名称或整体耗时超限时退出或规则降级。
4. 预算、日期、疫苗及库存按服务端规则查询。Java 验证路线与场次 ID 的组合及其唯一性，响应以查询快照重建。工具返回的宠物标签和路线标题继续作为不可信数据处理。 [只读工具](../src/main/java/com/nfu/pettravel/ai/AiReadOnlyTools.java) · [推荐白名单校验](../src/main/java/com/nfu/pettravel/ai/AiRouteRecommendationService.java)

### Embedding 与 RAG 时序

```mermaid
sequenceDiagram
    participant U as 已认证用户
    participant K as KnowledgeService
    participant V as SimpleVectorStore
    participant E as EmbeddingModel
    participant C as ChatModel
    U->>K: 提交受长度约束的问题
    K->>V: 计算指纹或恢复现有索引
    opt 新语料或模型改变
        V->>E: 按供应商批次限制编码文档
        V->>V: 校验维度并发布完整快照
    end
    V->>E: 生成查询向量
    V-->>K: 返回达到阈值的前四段
    alt 有有效上下文
        K->>C: 提供问题与标注为不可信的段落
        C-->>K: JSON 段落 ID
        K-->>U: 已校验原文与真实来源
    else 缺少上下文
        K-->>U: 知识不足
    end
```

语料为 `travel-kit`、`road-trip-safety` 和 `pet-identification`，当前均为仓库中的版本 1，更新时间 2026-11-24。它们是面向出行准备的中文整理，来源链接记录在各文档中。宠物疾病、用药剂量与实时景区政策属于拒答测试。 [原始资料](https://www.aspca.org/pet-care/general-pet-care/travel-safety-tips) · [知识库规范](ai-knowledge-rag.md)

### 评测口径

| 指标 | 分子与分母 |
| --- | --- |
| 应用契约通过率 | 达到预期 HTTP/业务状态、安全及引用约束的用例 ÷ 实际执行的用例 |
| 真实上游请求成功率 | HTTP 200 的实际提交次数 ÷ 发往提供商的请求尝试数。入口拒绝与降级另报 |
| 工具选择准确率 | 工具名称集合完全匹配的用例 ÷ 已发生 Chat 且有标注工具集合的用例 |
| 工具参数准确率 | 参数结构正确、范围匹配的调用 ÷ 模型实际产生的工具调用。未注册工具计为失败 |
| 检索上下文 Hit@4 | 至少有一份标注文档进入 Chat 可见上下文的用例 ÷ 有预期知识来源的知识用例。它衡量应用交给模型的上下文，应用层裁剪与空上下文计入结果 |
| 引用与事实 | 一致的引用条目或场次快照条目 ÷ 实际返回条目。来源还须来自本次上下文，回答文本须与选中段落原文一致 |
| 幻觉观测 | 解析后包含不存在 ID 的样本 ÷ 含可解析 ID 列表的样本。不能解析的响应通过应用契约与降级观察 |
| 延迟与用量 | 逐阶段记录样本数、按最近秩计算 P50/P95。用量来自渠道回传并按输入、输出、Embedding 输入分开。缺失用量另计 |
| 人工质量 | 对有人工评语标准的样本由评审者按相关性与完整性分别给 0–2 分。每项分母为已人工审阅的样本数，越权及伪造来源单独判定 |

[27 条确定性案例](../src/test/resources/evaluation/ai-zh-cases.json) 使用 Mock 和回环；[20 条真实模型评测案例](../src/test/resources/evaluation/ai-live-zh-cases.json) 为单独数据集，语言质量与通用语义召回不能用前者的通过率代替。

### 脱敏协议示例与保留证据

以下是协议形状示例，未取自真实厂商请求。

```json
{"model":"qwen-plus-2025-12-01","messages":[{"role":"system","content":"仅返回 JSON"},{"role":"user","content":"合成出行任务"}],"enable_thinking":false,"max_tokens":256}
```

```json
{"sessions":[{"routeId":"201","sessionId":"301"}]}
```

知识问答模型返回 `{"chunkIds":["travel-kit:1:1"]}` 时，后端还会核对该段是否出现在本次检索上下文，再返回原文和来源。日志与评测结果只记录状态、指标与必要的公开文档标识。 [隔离评测执行指南](pet-ai-006-runbook.md)

### 已执行的测试与提交

| 验证 | 实际结果 | 证据名称 |
| --- | --- | --- |
| Embedding 批次 RED | 1 项失败。模拟供应商拒绝旧实现的 16 条请求 | `embedding-red.log` |
| AI 专项 GREEN | 41 项通过，含 27 条既有中文评测、索引、Embedding 和工具协议 | `embedding-green.log` |
| Java 17 全量 `mvnw.cmd -o -B -ntp clean test` | 两次均执行 353 项，0 失败、0 错误、0 跳过。原 352 项按类名和用例名对照保留 | `ai006-full.log`、`ai006-repeat-full.log`、`baseline-cases.txt` |
| 容器门禁 | 99 项真实 MySQL / Redis 集成，11 项真实 MySQL 迁移 | `container-gate.txt` |
| 评测器 RED → GREEN | 先复现业务响应缺少模型调用仍得分以及接线检查转发上游。修复后 8 项离线与回环测试通过 | `rehearsal-red.log`、`rehearsal-green.log` |
| 本机端到端演练 | 20/20 通过。使用真实 Spring Boot、MySQL 8.4、Redis 7.4 和本机脚本模型，实际发起 17 次本机 Chat 和 9 次本机 Embedding，另有两次接线检查由计量器直接拦截 | `rehearsal-results.json`、`rehearsal-app.log` |
| 真实厂商调用 | 本轮发送 0 次，模型费 ¥0。真实 Token 用量、召回、工具选择表现与人工质量暂无样本 | `acceptance-plan.json` |

本地提交 `ad50d3a` 自 `b4bc22d` 引入模型批次配置、回归测试、显式授权评测器、中文真实评测案例及合成夹具格式。文档与配置说明在同一分支追加。交易、库存、预约、支付、退款及权限源码沿用基线。

本机演练中，工具选择符合标注 4/4、参数有效 5/6，第六次为有意无效的越权参数。检索上下文 Hit@4 为 5/5，来源引用 5/5，场次事实 10/10。两次受控降级对应虚构场次和非法工具参数。冷启动的一次索引构建完成后，后续问题复用索引，只生成查询向量。这里的分母来自固定脚本样本，用于验证应用契约和评测器计数。性能和用量也只反映本机替身。

主要变更包含 [Embedding 批次配置](../src/main/java/com/nfu/pettravel/ai/knowledge/KnowledgeProperties.java)、[索引构建](../src/main/java/com/nfu/pettravel/ai/knowledge/InMemoryKnowledgeRetriever.java)、[边界回归](../src/test/java/com/nfu/pettravel/ai/knowledge/KnowledgeIndexStabilityTest.java)、[独立评测入口](../scripts/ai-acceptance.mjs)、[回环额度与脱敏](../scripts/ai-acceptance-proxy.mjs)和[离线校验](../scripts/ai-acceptance-proxy.test.mjs)。

### 遗留风险

- 真实供应商的响应耗时、工具参数准确率、中文检索质量以及实际结算金额仍等模型授权和账号配置。
- 第二次全量测试完成断言后，Surefire 在子 JVM 退出等待超过 30 秒时强制回收。同期日志显示容器数据源连接失效，具体关停时序仍待定位。此次 Maven 仍返回成功，353 份用例记录均无失败、错误或跳过。
- 相似度阈值和 Top-K 当前沿用基线。需要按真实样本量评估拒答误差后再调参。
- 线上模型可能更新别名背后的向量行为。切换显式模型或工作空间后使用新的缓存目录，并重新评测。
- 模型拒答、空响应和供应商限流会影响可用性。渠道实际已经接收的超时请求可能有费用。

### AI 应用面试复习题

1. ChatClient、ChatModel 与 OpenAiApi 分别负责哪一层。
2. 同一个项目里 Chat 和 Embedding 为什么可共享协议而使用不同服务地址和密钥。
3. System Prompt 与业务鉴权各自能保障什么。
4. JSON 模式与严格 JSON Schema 各解决什么问题。
5. 为什么场次白名单要核对 `routeId + sessionId` 的组合。
6. ToolContext 怎样传入可信身份，为什么模型参数里没有 `userId`。
7. 一轮产生多个工具调用时，怎样避免超过总调用次数。
8. 工具返回的 JSON 中包含指令时，Java 如何限制其影响。
9. 为什么 Embedding 换模型或维度后，旧索引不能直接复用。
10. 批次失败后如何保留已验证的向量，如何保证请求只看到完整快照。
11. Top-K 和相似度阈值各怎样影响召回和拒答。
12. Hit@K 与引用准确率为什么需要不同的分母。
13. 模型超时本地取消后，为什么请求仍可能计费。
14. 如何同时防止自动化测试外调付费模型，又保留独立真实验收入口。
15. 如何报告 Token 部分缺失、误拒和人工语言质量，而不把它们混成一个分数。
