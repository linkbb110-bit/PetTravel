# PET-AI-004 宠物出行知识问答

基于 `a21485e` 开发，继承路线推荐、Tool Calling 与 JWT 动态撤权。新增 `POST /api/ai/knowledge/ask`，适用于出行准备、随身装备和一般安全事项。访问权限沿用 `/api/**` 的数据库动态鉴权。知识问答业务不查询宠物或路线库。

## 架构与版本

Java 17、Spring Boot 3.5.16 和 Spring AI 1.1.8 沿用基线。只新增 BOM 管理的 `spring-ai-vector-store`。使用现有的 `spring-ai-commons` 中的 Document、TokenTextSplitter，以及 `spring-ai-openai` 中的 OpenAiEmbeddingModel。复用 AI-002 的 OpenAI 兼容 HTTP 客户端构造，单次尝试并拒绝重定向。

| 方案 | 在本任务中的取舍 |
| --- | --- |
| QuestionAnswerAdvisor | 能向用户消息追加向量检索内容。1.1.8 需要 spring-ai-advisors-vector-store，本轮需要业务层精确核对实际发送的片段 |
| RetrievalAugmentationAdvisor | 模块化检索、结果处理和上下文增强，便于复杂流程。本轮单次检索，增加 spring-ai-rag 的收益有限 |
| 显式 SearchRequest → ChatClient | 采用此方案。Java 在同一流程控制空结果退出、上下文字符数、引用白名单和总时限。KnowledgeRetriever 是更换存储实现的边界 |

向量存储选用进程内 SimpleVectorStore。启动时依赖开关和模型配置，仅在首个有效问答请求时准备索引。纯本地部署可将已安装、提供 OpenAI 兼容接口的 Chat/Embedding 服务作为配置目标。远程选项使用已有 OpenAiEmbeddingModel 与 ChatClient。两者都需要先为所用模型核对实际维度、中文检索效果和协议。本轮没有运行已训练的本地或远程 Embedding 模型。 [Spring AI 1.1.8 Advisor 文档](https://github.com/spring-projects/spring-ai/blob/v1.1.8/spring-ai-docs/src/main/antora/modules/ROOT/pages/api/retrieval-augmented-generation.adoc) · [OpenAiEmbeddingModel 1.1.8](https://github.com/spring-projects/spring-ai/blob/v1.1.8/models/spring-ai-openai/src/main/java/org/springframework/ai/openai/OpenAiEmbeddingModel.java)

## 资料与维护

内置语料位于 `src/main/resources/knowledge/pet-travel/`。内容是依据 ASPCA《Travel Safety Tips》撰写的中文摘要。版本和日期标记本项目的摘要版本与核对日期。涉及托运规定、病症判断和用药的内容未纳入。测试使用临时目录、`fixture-*` ID、`example.test` 网址和程序生成的向量。 [ASPCA 原始资料](https://www.aspca.org/pet-care/general-pet-care/travel-safety-tips)

| 文档 ID | 内容 |
| --- | --- |
| road-trip-safety | 适应短途乘车、通风运输箱、固定运输箱和停车注意事项 |
| travel-kit | 饮水、食盆、牵引绳、清理用品与熟悉的随身物品 |
| pet-identification | 身份牌和临时联系方式核对 |

每个 UTF-8 .md 或 .txt 文件包含一段 JSON 头部和正文。示意结构如下。

```text
---
{"id":"travel-kit","title":"宠物出行装备清单","source":"ASPCA · Travel Safety Tips","sourceUrl":"https://www.aspca.org/pet-care/general-pet-care/travel-safety-tips","version":"1","updatedAt":"2026-11-24"}
---

出行装备可从日常需要准备……
```

1. 运维可以用 `PETTRAVEL_AI_KNOWLEDGE_DIRECTORY` 指向只允许维护者写入的绝对路径。该目录取代内置语料，仅扫描直属 Markdown 和 TXT 文件。运维更新前应审核来源、正文及上下文，避免添加私人资料、临床建议或动态法规。上线资料需要有可核对的 HTTPS 来源。
2. 同一 ID 更新时，保留 ID 并递增版本、更新日期。先写同目录非 .md/.txt 临时文件，写完后用原子重命名替换。需要删除时，从目录移出对应文件。内置语料通过重新打包发布更新。
3. 读取时校验 UTF-8、字段、正文和大小，整理换行与尾部空格。按文档 ID 排序，同一 ID 与内容相同的重复文件合并，相同 ID 内容冲突则报不可用。同正文的不同 ID 保留排序最前的一份。
4. 把正文分为约 100 token 的片段，记录 `documentId:version:chunkNumber`、标题、来源、版本、核对日期与序号。如果 token 分块损坏字符或遗漏有效正文，则按原文 Unicode 码点分块。逐文档去重。原始文件保留，由文档 ID、版本和分块序号定位响应使用的正文。
5. 每次提问比较当前有效语料与已索引快照。快照未变时复用文档向量。变更时构建完整新索引，成功后发布。读入、解析或向量构建失败时，本次返回 UNAVAILABLE，旧索引不用于回答该请求。已开始的请求使用自己的快照，删除会反映在随后重新读取语料的请求中。

MVP 上限为 24 份文档、每份 16 KiB、全库 120 片段、每片段 600 字符。分块或导入超界时要求维护者缩减资料。每批最多 16 个片段一起向量化，查问仍需要独立的查询向量请求。语料变更时的完整重建必须在总预算内完成。若多批请求导致冷启动超时，后续请求会从头重建并可能重复计费，应缩减语料或根据实测调高预算。更大规模需要独立的离线构建与发布机制。

## API 与结果

请求携带现有 `Authorization: Bearer <JWT>`，JSON 正文示例为 `{"question":"出行应该带哪些装备？"}`。问题非空且最长 500 个 Java 字符，控制字符和 Unicode 格式控制符受限。业务上下文不附加 JWT、用户 ID、密码、数据库连接信息或个人档案。问题文本会交给配置的模型服务，输入时应避免粘贴凭据或私人信息。

下例展示可核对的响应格式，真实模型运行时片段取决于实际检索和选择结果。

```json
{
  "code": 0,
  "message": "success",
  "data": {
    "mode": "ANSWERED",
    "answer": "出行装备可从日常需要准备：熟悉的宠物食品、充足的饮水、盛水和喂食用的碗、牵引绳、清理排泄物的袋子及相关出行文件。",
    "sources": [{
      "documentId": "travel-kit",
      "chunkId": "travel-kit:1:1",
      "chunkNumber": 1,
      "title": "宠物出行装备清单",
      "source": "ASPCA · Travel Safety Tips",
      "sourceUrl": "https://www.aspca.org/pet-care/general-pet-care/travel-safety-tips",
      "version": "1",
      "updatedAt": "2026-11-24"
    }]
  }
}
```

| data.mode | 结果 |
| --- | --- |
| ANSWERED | 最多三段固定资料的摘录，来源顺序对应段落 |
| INSUFFICIENT_KNOWLEDGE | 无相关检索结果，或模型只返回空片段列表 |
| NOT_CONFIGURED | 知识问答关闭，或 Chat/Embedding 服务未齐备 |
| TIMEOUT | 超出总预算或检测到模型调用超时 |
| UNAVAILABLE | 模型或语料异常、向量不合规、线程池已满 |
| INVALID_RESPONSE | 模型格式不合规、试图调用工具或选择本次 Prompt 中不存在的片段 ID |

以上业务结果使用 HTTP 200，失败与知识不足的 sources 为空。验证失败为 400，JWT 失效为 401，禁用账号为 403，鉴权查询异常沿用 503。

```json
{
  "code": 0,
  "message": "success",
  "data": {
    "mode": "INSUFFICIENT_KNOWLEDGE",
    "answer": "目前知识库中没有足够相关的资料来回答这个问题。",
    "sources": []
  }
}
```

## 初学者调用链

```mermaid
flowchart LR
    A[JWT 验证和问题校验] --> B[读取知识文档并复用索引快照]
    B --> C[将问题转成向量]
    C --> D[按相似度取相关片段]
    D -->|有片段| E[ChatClient 选择片段 ID]
    D -->|无片段| F[知识不足]
    E --> G[Java 校验 ID 并回填原文与来源]
```

Document 是 Spring AI 的文本与元数据容器。Embedding 把文本变成数字向量，由同一模型同时处理正文和问题。相似度搜索根据向量距离选出最接近的资料。ChatClient 收到固定系统指令和一条 JSON 数据消息，问题、片段原文都放在数据消息中。模型只能提交最多三个片段 ID。Java 检查 ID 来自实际送到模型的片段，然后按选择顺序拼接原文及来源。

默认评分阈值为 0.65，采用 SimpleVectorStore 的相似度评分。最多检索 4 段，JSON 负载最多 4096 字符，另有固定系统指令。模型答案不采用自由文本，避免将模型自行生成的内容或链接当成已验证知识。受污染的语料仍可能影响选段，其正文也可能被作为摘录展示，因此语料发布需要事前审核和写权限控制。客户端展示正文时按文本处理。

检索、首次导入和模型调用共享 PETTRAVEL_AI_REQUEST_TIMEOUT（默认 10 秒）。后台使用 2 个线程、无排队，超时取消。数据库 JWT 鉴权在该预算之外。客户端传输仍有连接和完整 HTTP 交换时限。自定义模型或底层调用若忽略取消，可能在响应返回后占用一个有界工作线程直到结束。

## 配置与联调

在 [PET-AI-002 的隔离开发环境](ai-provider-integration.md) 启动应用。知识问答默认关闭。

| 环境变量 | 默认值或用途 |
| --- | --- |
| PETTRAVEL_AI_KNOWLEDGE_ENABLED | false，需要显式设 true |
| PETTRAVEL_AI_ENABLED | 现有模型总开关 |
| PETTRAVEL_AI_PROVIDER / BASE_URL / MODEL | 复用现有 openai-compatible 提供商、基地址和聊天模型配置 |
| PETTRAVEL_AI_API_KEY | 聊天密钥，只从环境读取 |
| PETTRAVEL_AI_EMBEDDING_API_KEY | 可选独立 Embedding 密钥，缺失时使用聊天密钥 |
| PETTRAVEL_AI_EMBEDDING_MODEL | 空，需明确配置提供商提供的 Embedding 模型 |
| PETTRAVEL_AI_EMBEDDINGS_PATH | /v1/embeddings |
| PETTRAVEL_AI_EMBEDDING_DIMENSIONS | 1536，校验实际向量长度，范围 1 到 4096 |
| PETTRAVEL_AI_KNOWLEDGE_THRESHOLD | 0.65，可设大于 0.5 且至多为 1 |
| PETTRAVEL_AI_KNOWLEDGE_DIRECTORY | 未指定时使用内置资料 |

索引与查询使用同一 Embedding 实例。校验响应向量个数、索引顺序、维度、有限数值和非零长度。更换模型、端点或维度后重启应用以重建索引。向量仅驻留内存。若本机服务允许无认证访问，可仅在本机演示进程中为兼容适配器提供非秘密占位值；远程服务须提供实际有效的环境密钥。

本轮真实 Embedding 语义质量与大模型端到端问答 **未验证**。自动化只使用确定性的合成 Embedding、Mock ChatModel 和本机协议替身。联调时可先安全配置密钥或可用的本地服务，核对 Embedding 形状，再用 JWT 分别请求装备类、无关问题与含指令的提问。对照资料核对实际片段和版本，记录相关性、用量、首次索引及重复问答耗时。用自建中文同义问法校准阈值再讨论部署。生产扩大语料前应评估离线构建、文件快照发布、多实例协调和配额。

## 文件和 TDD 记录

| 文件或目录 | 职责 |
| --- | --- |
| [KnowledgeController](../src/main/java/com/nfu/pettravel/ai/knowledge/KnowledgeController.java) 与 [KnowledgeAnswer](../src/main/java/com/nfu/pettravel/ai/knowledge/KnowledgeAnswer.java) | 请求校验和包含来源的结果契约 |
| [KnowledgeCorpus](../src/main/java/com/nfu/pettravel/ai/knowledge/KnowledgeCorpus.java) 与 [知识文档](../src/main/resources/knowledge/pet-travel/) | UTF-8 读取、清洗、元数据、去重和分块 |
| [KnowledgeRetriever](../src/main/java/com/nfu/pettravel/ai/knowledge/KnowledgeRetriever.java) 与 [InMemoryKnowledgeRetriever](../src/main/java/com/nfu/pettravel/ai/knowledge/InMemoryKnowledgeRetriever.java) | 检索抽象、原子快照和内存向量搜索 |
| [CheckedEmbeddingModel](../src/main/java/com/nfu/pettravel/ai/knowledge/CheckedEmbeddingModel.java) | 批量导入及验证向量维度、索引和数值 |
| [KnowledgeService](../src/main/java/com/nfu/pettravel/ai/knowledge/KnowledgeService.java) | 总时限、上下文、模型响应白名单与原文渲染 |
| [KnowledgeConfiguration](../src/main/java/com/nfu/pettravel/ai/knowledge/KnowledgeConfiguration.java)、[KnowledgeProperties](../src/main/java/com/nfu/pettravel/ai/knowledge/KnowledgeProperties.java)、[AiModelConfiguration](../src/main/java/com/nfu/pettravel/ai/AiModelConfiguration.java) | 开关、独立模型组装和复用 HTTP 传输构造 |
| [POM](../pom.xml)、[应用配置](../src/main/resources/application.yml) | BOM 依赖及运行参数 |
| [AiKnowledgeAskTest](../src/test/java/com/nfu/pettravel/ai/AiKnowledgeAskTest.java)、[语料与协议测试](../src/test/java/com/nfu/pettravel/ai/knowledge/) | HTTP 契约、文档生命周期、来源、权限、故障及本机 Embedding 协议 |

第一次运行新 HTTP 合约得到 15 项中 14 项断言失败，执行错误为 0，JWT 拦截用例通过。实现后第一轮通过 14 项，分块夹具的重复段被去重，改用内容有差异的长文后 20 项通过。批量导入单测先复现逐片段调用导致的断言失败，再通过批量修复。独立评审发现 Unicode 截断会损坏引用原文，新增测试先复现断言失败，再用原文校验和码点回退解决。补充带合法引用和工具调用的注入测试后，最终 24 项定向测试全部通过。

最终 `.\mvnw.cmd clean test` 于 2026-11-24 16:58:08 +08:00 完成，退出码 0。共有 35 个测试类，按测试类名和方法名与 `a21485e` 的 Surefire 报告逐项比对。

| 范围 | 执行 | 失败 | 错误 | 跳过 |
| --- | ---: | ---: | ---: | ---: |
| PET-AI-003 基线 | 172 | 0 | 0 | 0 |
| 知识问答 HTTP 契约 | 21 | 0 | 0 | 0 |
| 语料分块与保真 | 2 | 0 | 0 | 0 |
| 本机 Embedding 协议 | 1 | 0 | 0 | 0 |
| 合计 | 196 | 0 | 0 | 0 |

基线包含隔离 MySQL 8.4 与 Redis 7.4 的四项真实容器测试，全部执行。原有 JWT、推荐、工具调用与库存回归通过。真实 Embedding 语义检索和真实 ChatModel 问答仍待联调。
