# PET-AI-005 技术报告

基于 `4d54a5d`，Java 17、Spring Boot 3.5.16 和 Spring AI 1.1.8。开发分支为 `codex/pet-ai-005-index-evaluation`。沿用 JWT、三条既有 AI 接口、SimpleVectorStore 和数据库容器测试。

## 真实模型准备

本次仅检查了环境变量存在性。运行环境缺少 CHAT 与 Embedding 密钥、配置模型名和显式服务地址。两个模型的真实联调均未执行。框架实现验证使用 Mock，传输验证使用 127.0.0.1 上的本机协议替身，两类结果单独记录。

| 项目 | 现有配置和验证要求 |
| --- | --- |
| Chat | `PETTRAVEL_AI_ENABLED=true`，`PETTRAVEL_AI_PROVIDER=openai-compatible`，`PETTRAVEL_AI_BASE_URL` 默认 https://api.openai.com，`PETTRAVEL_AI_COMPLETIONS_PATH` 默认 /v1/chat/completions。显式填 `PETTRAVEL_AI_MODEL`，通过进程环境注入 `PETTRAVEL_AI_API_KEY`。 |
| Embedding | RAG 开关为 `PETTRAVEL_AI_KNOWLEDGE_ENABLED=true`。设置 `PETTRAVEL_AI_EMBEDDING_MODEL`、`PETTRAVEL_AI_EMBEDDING_DIMENSIONS`。维度默认 1536，允许 1 至 4096。配置值用于校验实际返回长度。端点由 `PETTRAVEL_AI_EMBEDDING_BASE_URL` 和 `PETTRAVEL_AI_EMBEDDINGS_PATH` 组成。前者空值继承 Chat 基地址，后者默认 /v1/embeddings。 |
| Tool Calling | 同一个 ChatModel 需要支持工具定义、返回带唯一 ID 的 `tool_calls`、接受匹配 call ID 的 tool role 消息，以及根据工具结果生成结构化内容。普通 Chat Completion 成功不足以验证这些要求。 |
| 鉴权 | 密钥只从环境读取。Embedding 支持 `PETTRAVEL_AI_EMBEDDING_API_KEY`。基地址与 Chat 完全相同时可沿用聊天密钥。基地址不同时必须提供独立 Embedding 密钥。应用 JWT 只用于 PetTravel 认证。 |

真实联调采用公开知识和隔离开发库的合成宠物、路线。第一次建议的上限为 **6 次 Chat、3 次 Embedding**。Chat 包含最小 Chat 请求 1 次、基础推荐 1 次、工具推荐最多 3 次、知识问答 1 次。Embedding 包含维度探测 1 次、内置小语料冷启动 1 批和知识查询 1 次。调整语料后按每 16 段一批重新计算预算。供应商单价与输出 Token 应在选定模型后核对。任何收费验证均需用户明确批准，预算用尽结束该次验证。随后再按批准范围运行真人评测。建议关闭自动预热以便精确计量首轮探测。

人工验收分别保存实际模型与端点记录、HTTP 状态、向量维度、工具调用轮数、用量与耗时。验证用户自己的浏览流程时对照冻结路线白名单和来源。常规启动及隔离 MySQL/Redis 配置沿用上轮说明。 [PET-AI-002 运行说明](ai-provider-integration.md)

## 索引初始化和恢复

- 每次查问读取并清洗有界语料，使用 SHA-256 标识规范化正文、文档元数据和版本、分块格式版本、模型身份与配置维度。相同内容和配置复用完整索引。重复查问仍执行查询 Embedding，重复导入不执行语料 Embedding。
- 单 JVM 使用一把可中断的构建锁。每批最多 16 段。整批完成校验后才进入构建进度。第二批失败时，第一个成功批次保留，下个请求继续对应指纹的未完成批次。语料或模型变化会使进度失效。
- 全部向量就绪后重建 SimpleVectorStore，一次性更新正在服务的索引。读取损坏语料或新指纹构建失败时返回受控结果。已经进入检索的请求使用自己的完整快照，后续请求重新核对语料。
- 默认按需初始化，延续请求取消和时间预算。设置 `PETTRAVEL_AI_KNOWLEDGE_WARMUP=true` 后，应用就绪时由独立后台线程预热一次。预热只构建语料索引，共用构建锁。问答在自己的时限内等待索引。启用预热会触发提供商调用，部署前确认额度。
- `PETTRAVEL_AI_KNOWLEDGE_INDEX_FILE` 可指向维护者专用目录下的单独文件，默认关闭。通过同目录临时文件和原子替换发布完整缓存。读取检验格式、长度、指纹、校验和、向量数量、维度和有限归一化值。恢复时由当前语料重建文本与引用元数据。校验失败从语料重建。应用拒绝覆盖语料扩展名、非常规文件和缺少本项目格式标记的文件。如果损坏涉及格式标记，确认路径后由维护者移出损坏文件即可恢复磁盘保存。用自定义注入的 EmbeddingModel 时，跨进程身份不可验证，使用进程内索引。
- 日志记录 `Knowledge index outcome`、`elapsedMs` 和该次构建的 `embeddingCalls`。恢复成功的语料批次计数为 0。索引缓存用于同主机同实例，完整性校验防意外损坏，目录 ACL 保护文件免遭篡改。

## 可观测性

Spring AI 1.1.8 为 ChatClient、ChatModel、EmbeddingModel、VectorStore 和工具调用提供 Observation。完整应用导出依赖启用 Observation/Actuator 的运行环境。项目已解析 Micrometer Core 1.15.12。此处使用应用级计量来覆盖 Mock、多个模型轮次和业务降级。通过 Spring 注入唯一或主 MeterRegistry 接入后续采集器。默认使用进程内 SimpleMeterRegistry，应用未暴露新的管理端点。 [Spring AI 1.1.8 可观测文档](https://github.com/spring-projects/spring-ai/blob/v1.1.8/spring-ai-docs/src/main/antora/modules/ROOT/pages/observability/index.adoc)

| 指标 | 读取方式 |
| --- | --- |
| pettravel.ai.chat | Timer，按 routes、routes-tools、knowledge 和 ok/error 统计模型调用次数和耗时 |
| pettravel.ai.embedding | Timer，index/query 分开，包含请求和向量响应校验 |
| pettravel.ai.index | Timer，进入构建阶段后的 built/restored/error 及用时。语料读取错误计入问答的 UNAVAILABLE |
| pettravel.ai.retrieval | Timer，包含查询向量化和相似度搜索 |
| pettravel.ai.retrieval.results | Summary，命中数量 |
| pettravel.ai.tokens | Counter，input/output/total，取提供商实际返回的计数。按 kind 分别读取，避免三者相加 |
| pettravel.ai.result | Counter，问答或推荐业务结果、超时、降级和错误 |
| pettravel.ai.tool | 每个已执行 Java 工具的 Timer。按 ok/error 计算错误率，未获准派发的工具由请求结果体现 |

标签来自固定阶段、工具和枚举结果。记录范围包括数字、状态和指标耗时。密钥、JWT、用户标识、问题、检索正文、工具参数、原始返回和底层异常正文不进入这些指标。原有 Chat 诊断日志继续仅记录配置模型、耗时和用量。

## 中文评测及复现

数据集位于 [ai-zh-cases.json](../src/test/resources/evaluation/ai-zh-cases.json)。27 条案例含稳定 ID、中文输入、场景、预期状态、允许的文档 ID、失败条件以及适用的人工质量标准。套件使用应用打包语料与隔离 H2 数据，采用有明确规则的合成 Embedding 与脚本 ChatModel。白名单检查通过实际 JWT、Spring MVC、向量库和 Spring AI Tool Calling 执行。

Surefire 的测试 JVM 按文档中的大写名称排除应用两项模型密钥环境变量，并以系统属性关闭启动预热。测试注入 Mock 模型或回环 HTTP 客户端。

```powershell
.\mvnw.cmd '-Dtest=AiChineseEvaluationTest,KnowledgeIndexStabilityTest,KnowledgeEmbeddingProtocolTest' test
.\mvnw.cmd clean test
```

| 指标 | 离线结果 |
| --- | --- |
| 确定性契约通过率 | 27/27 |
| 有答案时来源精确匹配 | 13/13，包含复用案例 |
| 无足够知识且零模型 Chat 调用 | 3/3 |
| 伪造来源、非检索来源及注入拒绝 | 3/3 |
| 工具权限拒绝及未知工具降级 | 3/3 |
| 过界路线 ID 降级 | 2/2 |
| 知识和路线超时降级 | 2/2 |
| 重复请求 | 响应和来源一致，热索引文档批次新增 0，查询 Embedding 新增 1 |
| 真实语义检索、回答相关性、语言质量 | 待实测和人工标注 |

真人评审先逐题确认选中来源和事实口径，再对相关性及完整性各记 0 至 2 分。0 表示不满足，1 表示部分满足，2 表示满足。合规和引用真实性采用通过或失败，不允许用高语言质量分抵消。带 `manualQuality` 的场景有具体复核重点。真实联调应报告准确引用率、拒答准确率、两项人工均分、索引和查询耗时分布，按模型和日期归档。

## 修改文件

| 路径 | 内容 |
| --- | --- |
| `ai/knowledge/InMemoryKnowledgeRetriever.java`、`KnowledgeIndexFile.java`、`CheckedEmbeddingModel.java` | 指纹单飞、批次续建、预热、缓存恢复和 Embedding 计量 |
| `ai/knowledge/KnowledgeConfiguration.java`、`KnowledgeProperties.java`、`KnowledgeService.java`、`application.yml` | 独立模型地址、开关和知识问答结果计量 |
| `ai/AiMetrics.java`、`AiModelConfiguration.java`、`SpringAiRouteRankingModel.java`、`AiRouteRecommendationController.java`、`AiToolRecommendationService.java`、`AiReadOnlyTools.java` | 现有模型、推荐、工具监控接点 |
| `AiChineseEvaluationTest.java`、`KnowledgeIndexStabilityTest.java`、`KnowledgeEmbeddingProtocolTest.java` 及评测 JSON | 离线评测、恢复并发和本机协议证据 |
| `pom.xml`、`README.md`、`docs/ai-knowledge-rag.md` 及本报告 | 测试模型凭据隔离、文档入口、历史索引行为更新和交付记录 |

## TDD 与评审记录

1. 失败续建测试先复现首批被重复调用。加入指纹构建进度后，问答、工具与 Embedding 协议定向 54 项通过。
2. 完成协议地址、恢复、并发和中文数据集后，首次定向 32 项通过。第一次全量 230 项通过，0 失败、0 错误、0 跳过。
3. 独立评审发现缓存路径误配可覆盖原始文档，以及忽略线程中断的 Embedding 实现可能在关停后继续预热。两项均先复现。修复后 10 项定向通过，评审复核无阻断项。
4. Maven 测试进程移除两个模型密钥变量，并固定关闭启动预热。最终回归使用假密钥传入 Maven，验证它们没有进入测试 JVM。

## 最终验收

`.\mvnw.cmd clean test` 于 2026-11-24 18:37:57 +08:00 完成，用时 2 分 20 秒，退出码 0。将 Surefire XML 按类名和用例名与 `4d54a5d` 的 196 项逐项比较。

| 类别 | 执行数 | 结果 |
| --- | ---: | --- |
| 基线 | 196 | 全部通过，缺失 0 项 |
| 中文确定性评测 | 27 | 全部通过 |
| 索引稳定性 | 7 | 全部通过 |
| 新增 Embedding 与测试隔离边界 | 3 | 全部通过 |
| 合计 | 233 | 0 失败、0 错误、0 跳过 |

Docker MySQL 8.4 与 Redis 7.4 的 4 项计入基线，均实际执行。已有 Chat 回环、Tool Calling 回环和两个 Embedding 地址场景通过。真实 Chat、真实 Embedding 和真人质量分数均待验证。使用 Mock 的恢复用例记录 `outcome=restored elapsedMs=93 embeddingCalls=0`，为本次单次测试记录。失败续建用例验证第二批首次失败后只重发失败批次。

范围审计显示库存、订单、恢复、对账和 JWT 业务实现相对基线无差异。原目录收藏改动留在原 worktree。

## 遗留风险

真实供应商接口兼容性、中文向量召回、误拒率和费用仍需联调。进程间构建锁和远程缓存留待多实例部署。变更或出错时，单飞锁可能让请求等待到其超时上限。已经到达供应商的调用即使本地取消也可能计费。保留下发配置时宜锁定模型版本，模型别名背后的权重变更无法仅靠地址和名称检测，需要切换显式模型标识或清除对应缓存。
