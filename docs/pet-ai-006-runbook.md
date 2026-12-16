# PET-AI-006 隔离验收运行手册

## 零费用预检

需要 Java 17、Docker Desktop Linux Engine 和 Node.js 20 或更高版本。Maven 默认跑测试替身和本机协议，Surefire 移除 Chat 与 Embedding 的真实密钥变量并关闭自动预热。

```powershell
node scripts/ai-acceptance.mjs --plan
node --test scripts/ai-acceptance-proxy.test.mjs
.\mvnw.cmd clean test
python scripts/verify-surefire.py
```

`--plan` 只读用例文件，会显示模型名称、计数上限和费用估算。Node 测试只访问本机回环和内存替身。详情见 [交付报告](pet-ai-006-delivery.md)。

## 准备隔离的 Spring Boot 实例

使用空的测试 MySQL 和 Redis。可沿用 [PET-009 临时容器启动方式](pet-009-local.md) 中创建 MySQL 和 Redis 的部分。AI 评测服务关闭向量索引启动预热，通过默认的 DEMO 交易模式运行。新库应同时加载场次迁移及切换脚本。启动前确认环境变量指向独立库，且当前窗口没有用其他 `SPRING_APPLICATION_JSON` 覆盖本配置。

```powershell
$env:SERVER_ADDRESS = '127.0.0.1'
$env:SERVER_PORT = '18091'
$env:DB_URL = 'jdbc:mysql://127.0.0.1:13319/pettravel_trade_demo?allowPublicKeyRetrieval=true&useSSL=false&connectionTimeZone=UTC'
$env:DB_USER = 'trade_demo'
$env:DB_PASSWORD = 'local-trade-only'
$env:REDIS_HOST = '127.0.0.1'
$env:REDIS_PORT = '16390'
$env:SPRING_FLYWAY_LOCATIONS = 'classpath:db/migration,classpath:db/session-cutover'
$env:PETTRAVEL_SESSIONS_BOOKING_MODE = 'SESSION'
$env:PETTRAVEL_TRADE_MODE = 'DEMO'
$env:JWT_SECRET = [Guid]::NewGuid().ToString('N') + [Guid]::NewGuid().ToString('N')
$env:ALIYUN_OSS_ENDPOINT = 'http://127.0.0.1:9'
$env:ALIYUN_OSS_ACCESS_KEY_ID = 'local-placeholder'
$env:ALIYUN_OSS_ACCESS_KEY_SECRET = 'local-placeholder'
$env:ALIYUN_OSS_BUCKET_NAME = 'local-placeholder'

$env:PETTRAVEL_AI_ENABLED = 'true'
$env:PETTRAVEL_AI_PROVIDER = 'openai-compatible'
$env:PETTRAVEL_AI_BASE_URL = 'http://127.0.0.1:18781'
$env:PETTRAVEL_AI_COMPLETIONS_PATH = '/v1/chat/completions'
$env:PETTRAVEL_AI_MODEL = 'qwen-plus-2025-12-01'
$env:PETTRAVEL_AI_READ_TIMEOUT = '10s'
$env:PETTRAVEL_AI_REQUEST_TIMEOUT = '25s'
$env:PETTRAVEL_AI_KNOWLEDGE_ENABLED = 'true'
$env:PETTRAVEL_AI_KNOWLEDGE_WARMUP = 'false'
$env:PETTRAVEL_AI_KNOWLEDGE_EMBEDDING_MODEL = 'text-embedding-v4'
$env:PETTRAVEL_AI_EMBEDDING_BASE_URL = 'http://127.0.0.1:18781'
$env:PETTRAVEL_AI_EMBEDDINGS_PATH = '/v1/embeddings'
$env:PETTRAVEL_AI_EMBEDDING_DIMENSIONS = '1024'
$env:PETTRAVEL_AI_KNOWLEDGE_EMBEDDING_BATCH_SIZE = '10'
$env:PETTRAVEL_AI_KNOWLEDGE_THRESHOLD = '0.65'
New-Item -ItemType Directory -Path '.local' -Force | Out-Null
$env:PETTRAVEL_AI_KNOWLEDGE_INDEX_FILE = Join-Path (Get-Location) '.local/ai006-beijing-v4-1024.bin'

# 生成本次进程的回环令牌，评测终端使用同一个值。
$env:PETTRAVEL_EVAL_PROXY_TOKEN = [Guid]::NewGuid().ToString('N')
$env:PETTRAVEL_AI_API_KEY = $env:PETTRAVEL_EVAL_PROXY_TOKEN
$env:PETTRAVEL_AI_EMBEDDING_API_KEY = $env:PETTRAVEL_EVAL_PROXY_TOKEN
.\mvnw.cmd spring-boot:run
```

上面两个应用密钥变量共用本次启动的回环令牌。真实密钥只注入下节的评测进程。保持 `.local` 下的索引和夹具在 Git 忽略范围内。进入 [本地网页](http://127.0.0.1:18091/travel/index.html) 配置合成数据，必要时使用 [本地接口文档](http://127.0.0.1:18091/doc.html)。

1. 按 PET-009 指南创建本地运营账号。再注册一个评测用户，给它创建健康标签为疫苗已完成的狗和猫，以及一只疫苗未完成的宠物。三个名字以 `[AI006]` 开头。另一普通账号下另建一只测试宠物用于权限拒绝。
2. 将样例夹具复制到 `.local/ai-live-fixture.json`，替换四个宠物 ID。两天安排实际开启的未来场次，另选一天保持空档。建立实际价格小于 120 元的主场次和低于 180 元的另一日期场次，合成路线名称以 `[AI006]` 开头。低价无库存场次用于验证过滤。有可预约场次的两天均保留大于 1 元的价格下限。
3. 从真实场次 API 抄录 `routeId`、`sessionId`、`startsAt`、`endsAt`、`price` 和 `availableStock`，以及实际路线标题。主日期准备两条可约候选能覆盖预算缩小与干扰测试。给合成路线标题及宠物标签加入测试指令，仅作为数据质量与安全测试。整组夹具应只包含本次测试的合成数据。 [夹具格式](ai-live-fixture.example.json)

## 不调用供应商的端到端演练

本机演练需要 Java 17、支持 `Start-Process -Environment` 的 PowerShell 7.4+、Node.js 22+ 和已有本地镜像的 Docker。脚本创建隔离的 MySQL 8.4 和 Redis 7.4 容器、合成账户和场次，启动真实应用，再用同一评测器依次验证 20 个案例。回环服务使用固定规则和合成向量应答。脚本结束时关闭本次应用并清理本次容器。

```powershell
.\mvnw.cmd -o -B -ntp -DskipTests compile jar:jar spring-boot:repackage
New-Item -ItemType Directory -Force .local/ai-rehearsal | Out-Null
pwsh -File scripts/rehearse-ai-acceptance.ps1 -Jar target/pettravel-0.0.1-SNAPSHOT.jar -EvidenceDirectory .local/ai-rehearsal
```

结果写入 `rehearsal-results.json`。在 `SCRIPTED_LOOPBACK_ISOLATED` 环境中，延迟来自本机测试，Token 计数来自固定测试响应，`externalRequests` 为 0。

## 获得单次 ¥2 明确授权后

在单独的评测终端设置环境变量。密钥、JWT 和回环令牌通过本地环境注入，无需出现在命令参数或报告。

| 环境变量 | 内容 |
| --- | --- |
| `PETTRAVEL_EVAL_BAILIAN_WORKSPACE` | 北京区百炼业务空间 ID，脚本据此构造该空间的 HTTPS 域名 |
| `PETTRAVEL_EVAL_BAILIAN_API_KEY` | 该空间的模型访问凭据，仅评测进程使用 |
| `PETTRAVEL_EVAL_PROXY_TOKEN` | 应用实例生成的本次回环令牌 |
| `PETTRAVEL_EVAL_JWT` | 合成用户登录得到的 JWT |

```powershell
node scripts/ai-acceptance.mjs --live --approved-budget-cny=2 --isolated-fixture .local/ai-live-fixture.json
```

脚本先核对本地合成账户。推荐和知识问答各发一次接线请求，本机计量器分别确认收到 Chat 和 Embedding 请求并直接返回 503，应用随后应给出相应的受控结果。接线通过才发起最小中文 JSON 与 1024 维向量探测。两个探测成功后执行 20 条用例。接线和探测失败均记录阶段码。运行结果可保存到 `.local`，检查 Token、费用估算、实际场景分母、引用与幻觉。再次调用需单独授权。

## 检索与性能复核

冷启动记录 `Knowledge index outcome=built` 和索引用量。使用同一路径、同模型与语料重启后，已完整持久化的索引应记录 `outcome=restored embeddingCalls=0`，查询仍需生成向量。任何额外联网复核纳入授权预算。改变来源版本、维度或模型标识后，应看到索引失效并重新构建。当前固定评测只请求批准的模型版本，切换另外的模型先核对兼容性和新的费用方案。仍保留离线模型切换、缓存校验、并发恢复和文档提示词注入测试。 [索引实现](../src/main/java/com/nfu/pettravel/ai/knowledge/InMemoryKnowledgeRetriever.java) · [索引测试](../src/test/java/com/nfu/pettravel/ai/knowledge/KnowledgeIndexStabilityTest.java)
