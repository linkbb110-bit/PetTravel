# PET-AI-008 持久化知识库交付

## 范围与兼容

基线 `457d86b`，独立分支 `codex/pet-ai-008-knowledge`。Java 17、Spring Boot 3.5.16、Spring AI 1.1.8 延续基线。新增 PDFBox 3.0.8 用于文本型 PDF。DOCX 仅读取标准 Word 文本节点。 [PDFBox 安全与资源边界](https://pdfbox.apache.org/security.html)

Qdrant 按 `qdrant/qdrant:v1.16.3` 固定，使用命名卷和可执行的 `/readyz` 健康检查。应用通过 Spring RestClient 调用 Qdrant REST，无需额外 Java gRPC SDK。Spring AI 继续负责 Document、文本分块、Embedding 与 ChatClient。官方 Qdrant 适配器采用 gRPC。本项目选择 REST 以明确控制写入确认、任务代过滤和删除条件，运行协议已由固定镜像验证。 [Spring AI Qdrant 文档](https://docs.spring.io/spring-ai/reference/api/vectordbs/qdrant.html) · [Qdrant 点数据与元数据](https://qdrant.tech/documentation/manage-data/points/)

| 环节 | 升级前 | 升级后 |
| --- | --- | --- |
| 来源 | 仓库 Markdown/TXT 和来源头 | MySQL 知识库、版本、任务与审计，原件交给本地文件适配器 |
| 索引 | 请求或预热构建 SimpleVectorStore，可恢复文件快照 | 独立任务认领、异步构建 Qdrant，再以 MySQL 确认就绪和发布 |
| 检索 | Top-K 余弦查询 | 向量与中文关键词两路召回、RRF、权限复核及可选重排 |
| 引用 | 打包资料原文与来源 | 当前权限下查看片段原文，历史只保存匿名引用标识 |
| 兼容 | SimpleVectorStore | `PETTRAVEL_KB_ENABLED=false` 保留原有轻量路径和原中文评测 |

## 实体关系

```mermaid
erDiagram
    KB_BOOK ||--o{ KB_DOCUMENT : contains
    KB_DOCUMENT ||--o{ KB_VERSION : versions
    KB_DOCUMENT o|--o| KB_VERSION : active_version
    KB_VERSION ||--o{ KB_CHUNK : extracts
    KB_VERSION ||--|| KB_JOB : schedules
    KB_VERSION ||--o{ KB_GENERATION : indexes
    KB_VERSION o|--o| KB_GENERATION : ready_generation
    KB_GENERATION ||--o{ QDRANT_POINT : persists
    SYS_USER ||--o{ KB_AUDIT : operates
    KB_BOOK {
        char id PK
        string name
        enum visibility
    }
    KB_DOCUMENT {
        char id PK
        char book_id FK
        enum state
        char active_version
        enum visibility
    }
    KB_VERSION {
        char id PK
        char document_id FK
        int revision
        string filename
        string format
        int byte_size
        char content_hash
        string source
        char ready_generation
        datetime file_purged_at
    }
    KB_JOB {
        char version_id PK
        enum state
        int attempts
        datetime lease_until
        int processed
        int total
        string error_code
    }
```

[领域 Flyway](../src/main/resources/db/migration/V20261215.02__create_managed_knowledge.sql) 增加七张表。[清理登记 Flyway](../src/main/resources/db/migration/V20261215.03__track_deleted_knowledge_file_cleanup.sql) 增加清理时间。保留既有历史迁移文件。空库与 `20261215.01` 升级均走真实 MySQL。应用回退时可关闭托管开关，保留新增表及文件。文档或版本是否可见由已提交的 MySQL 状态决定。

## 索引与一致性

```mermaid
sequenceDiagram
    participant A as 管理员
    participant DB as MySQL
    participant FS as 本地暂存
    participant W as 异步索引器
    participant Q as Qdrant
    A->>FS: 格式初验并暂存原件
    A->>DB: 注册版本、原始哈希、PENDING 任务及审计
    W->>DB: SKIP LOCKED 领取任务，创建生成代及租约
    W->>FS: 核对哈希并解析分块
    W->>W: 按批编码
    W->>Q: 幂等 upsert，并等待写入确认
    W->>DB: 检查租约和代号，提交分块和 READY
    A->>DB: 发布就绪版本到 active_version
    A->>DB: 下架或删除，立即撤销访问
    W->>Q: 退役代精确删除与当前代分块集合对账
    W->>FS: 删除满足保留窗口的已删除文档原件
```

- 上传按知识库行锁检测当前非删除文档下的相同原始文件 SHA-256。相同语义的不同二进制文件仍可作为不同版本。这项取舍避免自动覆盖来源信息。
- 新版本就绪后需要明确发布。工作器使用自己的调度线程，避免模型等待阻塞关单或交易补偿。每次认领有独立生成代。租约过期可由新工作器认领，检查点续租，自动尝试最多四次并指数退避。文件解析失败需要管理员修正或重试。
- `VectorProfile` 的哈希组合包含模型来源与版本、维度、分块版本及 Cosine。确定性向量专属命名空间与外部模型命名空间分离。逻辑 Chunk ID 通过版本、分块算法、序号及原文稳定派生。物理 point 另含生成代，迟到工作器的写入无法替换新一代。
- Qdrant 保存向量及 `chunk/book/document/version/generation` 标识，文档正文由 MySQL 回查。远程写入完成后，才在短事务内替换对应版本的分块、就绪代和任务状态。事务回滚留下的向量没有发布权限，随后清理。
- 维护对账逐步比较当前代的 Chunk ID 集合。数量相同但标识错配也会撤出该代并重新登记索引任务。后端失联时保持 MySQL 发布状态，能够可靠匹配时用已授权关键词降级。
- 已删除文档先撤权，退休代经过至少两分钟才物理删除向量。删完向量后清理该版本原件和分块正文，保留文档标识、版本、状态与审计。旧发布版本保留短暂窗口后退休，回滚到旧版需要它仍就绪或先重建。晚到的退休代向量由后续维护轮次再次清理。
- 上传上限 1 MiB，限制 DOCX 展开字节、条目数量和 XML 外部资源。PDF 文本提取单独运行在 96 MiB 子 JVM，12 秒硬时限，限制页数、输出和解析缓存。只接收有效文本，扫描版交由未来 OCR。应用配置和外部凭据不进入解析进程。

## 排名、拒答与权限

关键词分支对查询做 NFKC 正规化，中文用相邻双字，其他文本用词项。参数化 MySQL 查询获取命中数量和排序。向量分支按可用生成代过滤，记录 Cosine 分数与名次。两路各自去重后使用 `RRF(d)=Σ 1/(60+rankᵢ(d))` 合并，单路缺失不计分。可选 `ManagedReranker` 只能为既有候选提供独立的有限分值，异常时保留融合排序。各分值均不是答案正确率。

调试接口同时返回片段、标题、来源、版本、向量分数与名次、关键词匹配数与名次、RRF 分数、重排分数和各链路耗时。Top-K 默认 4，向量阈值默认 0.45。向量召回之后按 MySQL 再核对生成代、已发布版本、文档和知识库双层范围。发送给 ChatClient 前以及模型选择来源后仍会校验可见性。模型只选择本次原文片段 ID。使用确定性向量时，普通问答还要求关键词匹配。无聊天模型时直接返回通过校验的片段，无证据时拒答。

`PUBLIC` 面向通过 JWT 校验的登录用户，`ADMIN` 面向当前管理员。普通问答只检索公共范围，管理员单独使用调试接口检查受限知识。受管引用在助手历史中保存脱敏标识及版本。历史引用接口打开时重查当前权限和发布版本，并发送禁止缓存头。文档下架、替换及撤权后，即使 Qdrant 仍有旧向量或历史消息尚在，也无法读取受限原文。旧的打包公开资料沿用原有链接和展示。

### 核心代码

| 职责 | 路径 |
| --- | --- |
| Collection 初始化、写入确认、过滤、精确删除和对账读取 | [QdrantKnowledgeStore](../src/main/java/com/nfu/pettravel/ai/knowledge/managed/QdrantKnowledgeStore.java) |
| 模型隔离指纹与稳定分块 | [VectorProfile](../src/main/java/com/nfu/pettravel/ai/knowledge/managed/VectorProfile.java)、[ManagedEmbedding](../src/main/java/com/nfu/pettravel/ai/knowledge/managed/ManagedEmbedding.java) |
| 状态切换、原始哈希与审计 | [KnowledgeCatalog](../src/main/java/com/nfu/pettravel/ai/knowledge/managed/KnowledgeCatalog.java) |
| 认领、退避、对账及清理 | [KnowledgeIndexWorker](../src/main/java/com/nfu/pettravel/ai/knowledge/managed/KnowledgeIndexWorker.java) |
| 文件识别与受限解析 | [KnowledgeFileParser](../src/main/java/com/nfu/pettravel/ai/knowledge/managed/KnowledgeFileParser.java)、[IsolatedPdfText](../src/main/java/com/nfu/pettravel/ai/knowledge/managed/IsolatedPdfText.java) |
| RRF、授权回查及检索调试 | [ManagedRetrieval](../src/main/java/com/nfu/pettravel/ai/knowledge/managed/ManagedRetrieval.java) |
| 运营界面、引用权限 | [知识库页面](../src/main/resources/static/travel/knowledge-admin.js)、[引用展示](../src/main/resources/static/travel/knowledge-view.js) |

### HTTP 契约

管理地址前缀 `/api/admin/knowledge`，基于动态 JWT 管理权限。创建、修改、上传、重建、发布、下架和删除均留审计。

| 方法和路径 | 用途 |
| --- | --- |
| GET /health 和 GET /audit | Qdrant 健康和最近 100 条操作记录 |
| GET、POST /books 和 PATCH /books/{book} | 查询、创建、修改知识库 |
| GET、POST /books/{book}/documents | 文档列表与 multipart 上传，传入 document 更新已有文档 |
| GET /documents/{document}/versions 和 GET /versions/{version} | 版本、任务进度、预览及分块 |
| PATCH /documents/{document}/visibility | 修改文档可见范围 |
| POST /documents/{document}/publish/{version} | 发布索引就绪的版本 |
| POST /documents/{document}/hide、DELETE /documents/{document} | 下架与删除 |
| POST /versions/{version}/reindex | 重建或重试任务 |
| POST /debug | 检索调试，接收 question 与可选 book |

用户路径 `POST /api/ai/knowledge/ask`，原文路径 `GET /api/ai/knowledge/citations/{chunk}`。助手继续使用原 SSE 接口。

## 本地启动与验收

已有项目本机配置参见 [本地服务启动](pet-009-local.md)。在独立本地库启动 MySQL 和 Redis 后执行：

```powershell
docker compose -f compose.knowledge.yml up -d --wait
$env:PETTRAVEL_KB_ENABLED = 'true'
$env:PETTRAVEL_KB_DETERMINISTIC = 'true'
.\mvnw.cmd spring-boot:run
```

管理页面 `/travel/index.html#knowledge`。用户对话 `/travel/index.html#assistant`。向量地址默认 `http://127.0.0.1:16334`，暂存根目录是 `.local/knowledge-files`。本地确定性模式无需外部模型凭据。独立浏览器演练自动生成临时的数据库、测试账号、向量库与证据。

```powershell
.\mvnw.cmd -o -B -ntp clean test
node --test scripts/knowledge-web.test.mjs scripts/assistant-web.test.mjs scripts/ai-acceptance-proxy.test.mjs
.\mvnw.cmd -o -B -ntp -DskipTests compile jar:jar spring-boot:repackage
New-Item -ItemType Directory -Force .local/knowledge-evidence | Out-Null
$playwright = 'C:\tools\playwright\package'
pwsh -File scripts/rehearse-knowledge-browser.ps1 -Jar target/pettravel-0.0.1-SNAPSHOT.jar -EvidenceDirectory .local/knowledge-evidence -BrowserRuntime $playwright
```

浏览器演练需要本机 Chrome、已有 Playwright 模块与 PowerShell 7.4+。运行脚本前准备固定容器镜像。脚本仅在回环绑定应用和容器，并检查所有者标签后清理演练容器。

## 证据与提交

| 阶段 | 本地提交 | 验证 |
| --- | --- | --- |
| A | `94a9715` | Qdrant 实际写入、隔离、幂等、删除及容器重启恢复 |
| B | `9654b48` | 旧库迁移、文档重复检测，TXT、Markdown、DOCX 与 PDF |
| C | `2e94d06` | 真实 MySQL 与 Qdrant，并发认领、Embedding 与向量库异常、新旧版本及写入回滚 |
| D | `09227c5` | 77 项专项通过，含原 27 项中文确定性评测、RRF、权限和引用 |
| E | `29b8171` | 13 项前端及评测脚本通过 |
| F | 分支最终提交 | 完整容器回归、浏览器流程、撤权、对账、评测与文档 |

Java 17 全量回归 **378 项通过**，0 失败、0 错误、0 跳过。对照 Surefire XML 按类名及用例名确认保留基线 366 项。原 113 项真实容器测试实际执行，增加 8 项知识库容器测试后共 121 项。Web 协议与评测器回归共通过 13 项。失败先行用例证明仅按数量对账会漏掉同数错配向量，修复后真实 MySQL/Qdrant 用例通过。对应日志为 `F-final-full.log`、`F-verification.txt`、`F-red.log`、`F-green.log` 和 `F-node.log`。

[中文评测集](../src/test/resources/evaluation/kb-zh-cases.json) 包含 12 条独立样本。8 条有预期来源，4 条要求拒答。Recall@4 使用每条样本覆盖相关文档数除以其标注相关文档数并取平均。Hit Rate@4 使用至少命中一份标注文档的样本比例。MRR 使用首个相关文档名次的倒数均值。引用命中使用落在标注范围的引用数除以实际引用数，并另查原文和版本。延迟使用调试接口总耗时，汇报最近秩 P50/P95。

| 本机确定性结果 | 实测 |
| --- | --- |
| Recall@4、Hit Rate@4、MRR | 均为 1.00，分母为 8 道可回答样本 |
| 引用及拒答 | 8/8 引用匹配预期版本和原文，4/4 无答案问题拒答 |
| 调试接口耗时 | 对 12 道样本，P50 为 9 ms，P95 为 11 ms |
| 外部模型请求 | 0 |

Chrome 桌面验证了上传、索引、发布、切换版本、检索和下架。390 像素视口的普通用户打开引用后验证了原文和版本，下架后回看历史时引用被拒绝。真实 MySQL、Redis 与 Qdrant 同时运行，浏览器演练结束时隔离库订单数为 0。打包应用成功提取了 PDF，重启后完成离线期间登记的任务且原 Qdrant 结果可查。产品内置浏览器连接不可用，实际验收使用本机 Chrome 与 Playwright。

证据文件为 `knowledge-admin.png`、`knowledge-citation-mobile.png`、`knowledge-browser.log`、`knowledge-restart.log`、`retrieval-evaluation.json` 和 `F-compose.log`。Compose 独立演练的健康接口返回 HTTP 200。

## 外部依赖与遗留技术债

- 真实百炼 Chat、真实 Embedding、中文语义评测、外部 Rerank 与 OSS 仍待厂商或生产环境验收。
- 扫描版 OCR、访问外部资料时的正式审批及生产备份恢复演练列为后续。当前 PDF 子进程控制内存、时间和输入输出，生产面向无信任来源时还应补充操作系统层沙箱。
- 当前知识管理列表显示最近 100 个知识库、单库 200 篇文档，单次向量查询授权范围最多 1000 个生成代。大语料优先完善分页、持久化倒排索引、Payload 索引与容量基准。
- 存储适配器适合单机，主机需要对原件目录保留可恢复的持久化存储。进程在原件暂存完成和数据库提交前异常退出时可能留下未登记原件，可根据文件版本 ID 定期对账。
- MySQL 对账验证点的分块标识集合。完整向量值、节点高可用、真实负载和权限变更跨模型调用窗口仍待在生产级环境专项验证。

## RAG 与向量数据库复习题

1. 为什么 MySQL 应承担知识可见性和版本权威？
2. Qdrant 的 point、payload、向量和 Collection 各负责什么？
3. 同维度的两个模型为何仍不能混用向量？
4. Content Hash、逻辑 Chunk ID 和物理 Point ID 有何区别？
5. 为什么 Qdrant upsert 要等待写入确认？
6. 为什么发布与索引构建需要分开？
7. 如何处理远程写入成功而 MySQL 事务回滚？
8. 为什么异步任务需要租约？
9. Fencing token 如何防止迟到工作器覆盖新代？
10. `SKIP LOCKED` 如何协助多个索引器并发认领？
11. 只比向量数量为什么不足以完成对账？
12. 为什么权限需要在召回后重查？
13. 词项切分如何影响中文匹配？
14. RRF 如何融合两个不同量纲的排名？
15. 相似度、关键词分数、RRF 和 Rerank 分数各如何解释？
16. 为什么历史引用应实时鉴权？
17. 怎样防止知识文档指令改变系统规则？
18. 为什么 PDF 解析要控制进程内存和时间？
19. Recall@K、Hit Rate、MRR 如何区别？
20. 如何把本机确定性评测逐步升级为真实语义评测？
