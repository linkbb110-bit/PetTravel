# PET-AI-002：模型协议联调与稳定性

基于 `2081259`，分支 `codex/pet-ai-002-provider-integration`。保留 PET-AI-001 的推荐、归属检查、候选 ID 白名单和响应格式；不升级任何依赖、不新增数据库迁移，不改库存 Lua、订单、补偿或恢复协议。

## 实现与配置审查

调用链仍为 JWT 数据库动态鉴权 → 本人宠物/候选查询 → Spring AI ChatClient → OpenAiChatModel → Java 白名单及数据库字段回填。支持的是 **OpenAI-compatible Chat Completions 协议**，不能据此声称任意提供商或模型已经验证。

| 环境变量 | 默认值 / 说明 |
| --- | --- |
| PETTRAVEL_AI_ENABLED | false；真实调用时设 true |
| PETTRAVEL_AI_PROVIDER | openai-compatible；其他值明确降级 |
| PETTRAVEL_AI_API_KEY | 必须由进程环境注入；源码、YAML、CLI 参数均不存密钥 |
| PETTRAVEL_AI_BASE_URL | https://api.openai.com；基地址，可包含服务方要求的路径前缀 |
| PETTRAVEL_AI_COMPLETIONS_PATH | /v1/chat/completions；注意与基地址合并后不要重复 /v1 |
| PETTRAVEL_AI_MODEL | 无默认模型，填写服务方实际支持的名称 |
| PETTRAVEL_AI_CONNECT_TIMEOUT | 2s；范围 10ms..10s |
| PETTRAVEL_AI_READ_TIMEOUT | 8s；范围 10ms..30s，保留兼容配置，现作为整个 HTTP 交换的上限 |
| PETTRAVEL_AI_REQUEST_TIMEOUT | 新增，10s；范围 10ms..30s，整个模型 HTTP 交换的总预算 |

实际模型 HTTP 总预算取 read-timeout 和 request-timeout 中较小值，默认 8 秒。启用配置时仍可注入测试 ChatModel，关闭开关优先。非 HTTP 的自定义 ChatModel Bean 需自行实现取消，不能把测试替身的注入能力当成任意传输的超时保证。

## 超时、异常与日志

原 SimpleClientHttpRequestFactory 仅限制单次读取等待，慢速持续返回可延长整体请求。本轮使用已有 Spring Framework 6.2.19 的 `JdkClientHttpRequestFactory` 和 JDK 17 HttpClient，无新依赖。Spring 的计时器在超时时取消等待中的响应或关闭已经返回的响应体，因此覆盖延迟响应头和慢分段 body。模型网关将截止后的 I/O/JSON 读取错误归入现有 MODEL_TIMEOUT。

该时限针对模型 HTTP 交换，**不是整个 API 的 SLA**；不覆盖数据库连接/查询、Tomcat 排队或 JVM 停顿。没有自建 Future 线程池，也不以丢下后台模型调用来伪造请求超时。

HttpClient 禁止重定向，RestClient 进一步拒绝 3xx。401、429（含 Retry-After）、500、503 均单次尝试；不等待后重试，不向客户端透露服务方错误正文。模型服务 401 表示服务方凭据错误，接口对已鉴权用户返回现有 `RULE_FALLBACK/MODEL_UNAVAILABLE`；本系统 JWT 失败仍返回自己的 401，不混用两种含义。

| 情况 | 推荐接口结果 |
| --- | --- |
| 延迟响应头 / 持续慢分段 body 超出预算 | RULE_FALLBACK / MODEL_TIMEOUT |
| 模型401、429、5xx、3xx或传输失败 | RULE_FALLBACK / MODEL_UNAVAILABLE |
| 非法JSON、候选外ID | RULE_FALLBACK / INVALID_RESPONSE |
| 未启用、缺密钥或模型名 | RULE_FALLBACK / NOT_CONFIGURED |
| 无候选 | NO_CANDIDATES，零模型调用 |

网关读取 ChatResponse 用量，只记录 `elapsedMs`、经字符过滤/长度限制的**配置模型名**、promptTokens、completionTokens、totalTokens；不打印请求、响应、异常正文、JWT 或 API Key。字段不可用时可能为 null；部分服务未返回用量时 Spring AI 会提供零值，不能把日志当作准确账单。模型名不冒充服务方实际路由到的底层模型。保留上轮 OpenAiChatModel 的 ERROR 日志级别，避免其空响应 WARN 泄露 Prompt。

依据：[Spring 6.2.19 HTTP 超时实现](https://github.com/spring-projects/spring-framework/blob/v6.2.19/spring-web/src/main/java/org/springframework/http/client/JdkClientHttpRequest.java)、[Spring AI 1.1.8 ChatResponse API](https://github.com/spring-projects/spring-ai/blob/v1.1.8/spring-ai-client-chat/src/main/java/org/springframework/ai/chat/client/ChatClient.java)。

## 本地启动（仅隔离开发数据）

1. 按 [README](../README.md) 配置 JDK17、JWT 和现有 OSS 必填项。使用全新临时 MySQL/Redis，避免连接已有业务库；不能用正式数据做联调。
2. 可新建以下开发容器。先通过部署密钥工具设置 MYSQL_ROOT_PASSWORD，命令只引用变量名称，不把密码写入命令行。容器不挂载已有数据卷：

```powershell
docker run --rm -d --name pettravel-ai002-mysql -e MYSQL_ROOT_PASSWORD -e MYSQL_DATABASE=pet_travel_db -p 127.0.0.1:3308:3306 mysql:8.4
docker run --rm -d --name pettravel-ai002-redis -p 127.0.0.1:6381:6379 redis:7.4-alpine
```

3. 等待 MySQL 就绪，用数据库客户端导入本仓库 `docs/mysql-baseline.sql`，仅导入这个新库。设置以下进程环境，密码来自已注入变量：

```powershell
$env:JAVA_HOME='C:\Program Files\Java\jdk-17'
$env:DB_URL='jdbc:mysql://127.0.0.1:3308/pet_travel_db?useUnicode=true&characterEncoding=utf8&serverTimezone=Asia/Shanghai'
$env:DB_USER='root'
$env:DB_PASSWORD=$env:MYSQL_ROOT_PASSWORD
$env:REDIS_HOST='127.0.0.1'
$env:REDIS_PORT='6381'
$env:PETTRAVEL_AI_ENABLED='true'
$env:PETTRAVEL_AI_PROVIDER='openai-compatible'
# 配置受信任服务的 BASE_URL / MODEL，通过密钥注入设置 PETTRAVEL_AI_API_KEY。
$env:PETTRAVEL_AI_REQUEST_TIMEOUT='10s'
.\mvnw.cmd spring-boot:run
```

Flyway 沿用现有迁移（包括 JWT auth_version）。未配置模型密钥时仍可启动并明确降级。开发容器清理仅针对以上两个明确名称，勿执行全局 docker prune。

## 手动真实模型冒烟

本轮环境未检测到 PETTRAVEL_AI_API_KEY，也未发现其他已配置的常见模型 Key，**没有执行真实收费模型请求或真实提供商端到端验证**。自动化测试均为 Mock 或本地 HTTP 服务。以下脚本只是联调准备，脚本本地通过也不意味着真实服务通过。

脚本：[scripts/ai-provider-smoke.ps1](../scripts/ai-provider-smoke.ps1)。无密钥时首先输出 SKIPPED 并退出0，不发请求。有密钥时要求提供本机隔离应用、JWT、本人有效宠物及真实候选快照；每次最多两个顺序请求，无重试。先最小模型 JSON 请求，成功后再调用推荐接口。任何阶段失败均不能记作真实联调成功。

1. 在新开发库通过现有用户/宠物/路线流程准备少量数据；模型不会创建这些数据。用现有登录接口获取 JWT，通过 PETTRAVEL_SMOKE_JWT 环境变量传入，勿粘贴到命令行或报告。
2. 查询与 API 完全相同的候选条件，把结果保存为临时 JSON 数组。ID 必须为字符串，价格为十进制数字，格式 `[{"routeId":"实际ID","title":"数据库真实标题","price":50}]`。实际数据由隔离库导出，示例不是可直接使用的候选：

```sql
SELECT CAST(id AS CHAR) AS routeId, title, price
FROM camp_route
WHERE status=1 AND is_deleted=0 AND available_stock>0
  AND price>=0 AND price<=100
ORDER BY price,id LIMIT 20;
```

3. 冻结该开发数据集，预算与导出条件保持一致；用本人宠物执行：

```powershell
# Key/JWT 已由进程环境注入；请替换真实宠物ID和候选快照路径。
$env:PETTRAVEL_SMOKE_PET_ID='本人宠物ID'
.\scripts\ai-provider-smoke.ps1 -IsolatedDatabase -Budget 100 -CandidateSnapshotPath "$env:TEMP\pettravel-ai-candidates.json"
```

输出只含阶段状态、配置模型名、耗时、可用 token 计数和路线数量。脚本拒绝重定向、非HTTPS远程模型地址及非本机推荐地址，单阶段 HttpClient 总时限15秒。最小请求验证 JSON `ok=true`；推荐请求要求 mode=MODEL，逐条验证 ID 属于快照且不重复，标题/价格与快照一致。服务端用量在安全应用日志查看。脚本不保存原始返回，不访问 SQL/Redis；人工另行核对联调前后的订单和库存快照未改变。

API Key 无效、额度不足、模型名称或参数不兼容时，应修正部署配置后手动再试；不要自动轮询收费服务。max_tokens/temperature/JSON 提示的兼容性必须对实际选用的模型验证，未支持原生 JSON Schema 的服务仍由 Java 严格校验返回。

## 自动化测试与修改文件

新增 `AiProviderEndpointTest` 10项，穿过真实 JWT、H2 Mapper、ChatClient 和本地 HTTP 服务，覆盖成功排序和字段真实性、用量脱敏日志、401/429/500/503、非法JSON/ID、延迟响应头、慢分段 body、重定向；每项验证请求只发一次，订单数和库存不变。其他原129项测试不修改断言。

TDD：初次新夹具漏填必填时间字段，先修正测试夹具；随后得到10项中4项断言失败、零执行错误的有效 RED。最小实现后，51项 AI 测试全部 GREEN。

独立评审无 Critical/Important，提出的两项 Minor 已修复并复核：候选快照显式 UTF8 解码；错误路径新增 CapturedOutput 脱敏断言。脚本编码问题先在 Windows PowerShell5.1 + 无BOM中文快照中复现，再完成修复。PowerShell5.1 与 PowerShell7 各6个本机假服务场景均符合预期：成功、未知ID、错误价格、401、302、无Key；这些脚本验证不计入 Maven 数量，也不是实际提供商验证。

最终 `.\mvnw.cmd clean test` 于2026-11-21 23:15:41 +08:00完成，退出0，用时1分43秒。Surefire XML核对：

| 范围 | 执行 | 失败 | 错误 | 跳过 |
| --- | ---: | ---: | ---: | ---: |
| 原PET-AI-001基线 | 129 | 0 | 0 | 0 |
| 新AiProviderEndpointTest | 10 | 0 | 0 | 0 |
| 合计（30个测试类） | 139 | 0 | 0 | 0 |
| 其中真实MySQL/Redis库存集成测试（已包含在基线） | 4 | 0 | 0 | 0 |

按classname#name与2081259基线归档逐项比对：129项全部保留，缺失0项，新增10项。真实容器内原8个Flyway迁移成功。原有129项测试文件、POM版本、业务Service/Mapper、Lua、迁移、鉴权与WebSocket相对基线均未修改。

真实模型联调状态：**NOT_EXECUTED_NO_API_KEY**。因此没有真实模型名称、请求耗时或token用量可报告；日志功能和本机假服务的用量断言已通过，不能把假服务数字当作真实消耗。

| 文件 | 改动 |
| --- | --- |
| [AiModelProperties.java](../src/main/java/com/nfu/pettravel/ai/AiModelProperties.java) | 新总预算、边界、兼容旧构造器 |
| [AiModelConfiguration.java](../src/main/java/com/nfu/pettravel/ai/AiModelConfiguration.java) | JDK HTTP传输、全响应截止、拒绝重定向 |
| [SpringAiRouteRankingModel.java](../src/main/java/com/nfu/pettravel/ai/SpringAiRouteRankingModel.java) | ChatResponse、耗时/用量日志、取消分类 |
| [application.yml](../src/main/resources/application.yml) | 新环境变量配置 |
| [AiProviderEndpointTest.java](../src/test/java/com/nfu/pettravel/ai/AiProviderEndpointTest.java) | 新增10项隔离协议与接口测试 |
| [ai-provider-smoke.ps1](../scripts/ai-provider-smoke.ps1) | 手动最小请求和推荐联调 |
| 本文、README、上轮说明、[计划](superpowers/plans/2026-11-21-provider-integration.md) | 配置、验收与历史边界说明 |

后续需用户在本机安全注入有效密钥并选择模型，完成一次受控真实冒烟，再评估提供商配额、并发限额和推荐质量。原有数据缺少地点、日期、适宠能力，本轮仍不对这些事实作保证。
