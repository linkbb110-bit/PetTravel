# AI 智能路线推荐 MVP

本功能基于 JWT 动态撤权提交 `dd0df7b`，开发分支为 `codex/pet-ai-001-route-recommendation`。新增一个只读推荐接口，无数据库迁移。原来的预约、库存 Lua、订单事务、取消补偿及对账协议保持不变。

## 技术选型与兼容性

| 组件 | 本分支版本及理由 |
| --- | --- |
| Java | 17，保持原版本 |
| Spring Boot | 3.5.16；Spring AI 1.1.x 对应 Boot 3.5.x |
| Spring AI | BOM 1.1.8，使用 `spring-ai-openai` 和 `spring-ai-client-chat` |
| MyBatis-Plus / Flyway | 保留 3.5.6 / 10.20.1，复用 Mapper 和迁移链 |
| Springdoc | 2.8.15；保留 Knife4j 4.1.0，排除其旧 Springdoc/Swagger 依赖 |
| Testcontainers | 由 Boot BOM 管理为 1.21.4，继续运行原隔离 MySQL/Redis 测试 |

最终测试 classpath 同时确认 JUnit Jupiter 5.12.2、MySQL Connector/J 9.7.0；它们随 Boot BOM 调整，原测试在该组合下完成回归。

先仅升级 Boot 并运行原 88 项测试，均通过。随后新增 `/v3/api-docs` 测试复现旧 Springdoc 的 `ControllerAdviceBean(Object)` 方法缺失，再局部替换为兼容版本。测试框架跟随 Boot BOM，未单独混用 JUnit 版本。

手工创建 `OpenAiChatModel` 和 `ChatClient`，不使用要求启动时必须提供密钥的自动配置 starter。这样没有模型配置时仍能启动应用并返回明确的规则降级结果。生产适配器确实通过 Spring AI 发出 Chat Completions HTTP 请求；自动化测试用 Mock `ChatModel` 或本机 HTTP 测试服务器。

选型依据：[Spring AI 版本兼容说明](https://github.com/spring-projects/spring-ai)、[Boot 3.5 系统要求](https://docs.spring.io/spring-boot/3.5/system-requirements.html)、[Spring AI 1.1.8 发布说明](https://spring.io/blog/2026/06/12/spring-ai-1-1-8-1-0-9-avaialble-now/)、[Springdoc 兼容矩阵](https://springdoc.org/v2/)、[ChatClient API](https://docs.spring.io/spring-ai/reference/1.1/api/chatclient.html)。

## 接口与数据边界

`POST /api/ai/routes/recommend`，请求头使用现有 `Authorization: Bearer <token>`。每次请求仍由 JWT 拦截器读取数据库当前账号状态、角色与 `auth_version`。

以下请求和响应 ID 仅为示例，调用时须替换为当前用户的真实宠物 ID：

```json
{"budget":100,"petId":"72","requirements":"希望带柯基轻松散步，尽量省钱"}
```

- `budget`：0 至 1000000，最多两位小数，表示单条路线价格上限；不包含系统没有记录的交通等费用。
- `petId`：正 Long，接受 JSON 整数或整数字符串；前端建议用字符串避免大整数精度丢失。拒绝小数和浮点指数表示，不允许截断后选择另一只宠物。
- `requirements`：非空，最多 1000 字符。

查询宠物必须同时满足 `id`、当前 `userId`、`is_deleted=0`。他人的、已删除的和不存在的宠物均返回相同 404，不向模型传递资料。沿用现有疫苗资格判断，不满足时返回 400。

候选路线直接查询 MySQL：已上线、未删除、路线级余量大于零、价格非负且不超预算，按价格及 ID 升序取前 20 条。余量只作为候选筛选条件，不返回给模型或客户端，不预扣，也不表示未来可预约。

模型只收到预算、自然语言需求、品种、月龄、疫苗状态、自报性格标签，以及候选路线的 ID、标题和价格。不会附带主人/宠物 ID、名字、头像、电话或密码。自由文本作为不可信 JSON 数据传递，不参与 Prompt 模板插值。

Prompt 要求模型返回 `{"routeIds":["74"]}`。Java 再验证：

1. 只允许 `routeIds` 一个字段，1 至 3 个不同的字符串 ID。
2. 每个 ID 必须属于本次候选集合，数据库中存在但不在本次集合的 ID 也不接受。
3. 拒绝重复字段、额外字段、尾随内容、坏 JSON、数字 ID 和超过 4096 字符的内容。
4. 使用候选数据库快照回填标题、价格，不返回模型编写的自由文本。

成功响应由现有 `ApiResponse` 包装，其 `data` 示例：

```json
{
  "mode":"MODEL",
  "fallbackReason":null,
  "routes":[{"routeId":"74","title":"真实路线标题","price":50}]
}
```

| mode | 含义 |
| --- | --- |
| `MODEL` | 模型完成排序，返回值已通过 Java 白名单验证 |
| `RULE_FALLBACK` | 取候选中价格最低、同价按 ID 排序的前 3 条；不声称已经理解全部自然语言要求 |
| `NO_CANDIDATES` | 没有候选，返回空列表，不调用模型 |

降级原因：`NOT_CONFIGURED`（关闭、提供商不支持、缺少密钥或模型名）、`MODEL_TIMEOUT`、`MODEL_UNAVAILABLE`、`INVALID_RESPONSE`。这些是 HTTP 200 的显式结果状态，客户端应展示其含义。非法输入为 400；JWT 无效/撤销为 401，禁用账号为 403，鉴权数据库不可用为 503，沿用 JWT 基线处理。

没有可靠的路线地理位置、日期/场次、适宠能力等结构化字段，本版本不生成或验证这些事实。模型只能基于标题与已有宠物特征排序，不能承诺满足地点、宠物准入或其他未建模条件。本接口也不创建订单。

## 配置

| 环境变量 | 默认值 / 说明 |
| --- | --- |
| `PETTRAVEL_AI_ENABLED` | `false`，启用真实模型时设置 `true`；关闭优先于已有模型 Bean |
| `PETTRAVEL_AI_PROVIDER` | `openai-compatible`，当前仅实现此协议适配器 |
| `PETTRAVEL_AI_API_KEY` | 无；仅从进程环境变量读取，不从 YAML、请求或 Java 配置属性绑定 |
| `PETTRAVEL_AI_BASE_URL` | `https://api.openai.com`；可配置受信任兼容服务的基地址 |
| `PETTRAVEL_AI_MODEL` | 空；设置提供商实际支持的聊天模型名称 |
| `PETTRAVEL_AI_COMPLETIONS_PATH` | `/v1/chat/completions` |
| `PETTRAVEL_AI_CONNECT_TIMEOUT` | `2s`，允许 10ms 至 10s |
| `PETTRAVEL_AI_READ_TIMEOUT` | `8s`，允许 10ms 至 30s |

通过部署平台的密钥注入功能设置 `PETTRAVEL_AI_API_KEY`，不要把真实值写入仓库或聊天记录。设置环境变量后重启应用生效。自动化测试固定关闭真实适配器；模型测试显式启用并注入 Mock，HTTP 协议测试使用本机临时端口和假密钥。

真实调用设置 temperature=0、max_tokens=256，最多尝试一次，不调用工具。PET-AI-002 后续补充了整个模型 HTTP 交换（包含慢分段响应体）的取消总时限，详见[接入说明](ai-provider-integration.md)；它仍不是数据库查询和应用排队的整体 API 时限。不同提供商对 `max_tokens`、temperature 和 Chat Completions 的兼容程度需要上线前单独冒烟验证。

应用不记录完整 JWT、密钥、Prompt 或原始模型响应。Spring AI 1.1.8 的模型类可能在 WARN 中打印空响应对应的 Prompt，故将该类日志级别设置为 ERROR；排障时避免启用 HTTP 请求头/请求体的敏感调试日志。

## 给 Java 初学者的调用链

可以把这次请求理解为“先查自己的业务数据，再请模型排序，最后由 Java 核对答案”：

1. **JWT 拦截器**先验证 Token，并从数据库检查当前用户能否访问；把用户 ID 放进 `UserContext`。
2. **Controller**接收 JSON。DTO 定义参数类型和校验规则；参数不合法时，业务查询尚未开始就返回 400。
3. **Service**从 `UserContext` 取用户 ID，调用现有 `PetInfoMapper` 查本人的宠物。`Mapper` 负责把 Java 查询条件变成 SQL。
4. **Service → CampRouteMapper**按预算及路线状态查询最多 20 条真实候选。此处都是 SELECT；不会预约或扣库存。
5. **SpringAiRouteRankingModel → ChatClient → OpenAiChatModel**把精简的 JSON 数据发送到配置的模型服务。模型只负责给候选 ID 排序，没有数据库或库存工具。
6. **Service**解析模型 JSON，检查每个 ID 都属于刚才的候选，再用原数据库记录组装响应。模型出错则明确标记规则降级。
7. **Controller**用已有 `ApiResponse` 返回结果。用户随后真正预约时，仍需经过原有预约接口及全部库存校验。

## 验证与冒烟

```powershell
# JDK 17；Docker Engine 应已可连接
.\mvnw.cmd '-Dtest=Ai*Test,SpringAiProviderTest' test
.\mvnw.cmd clean test
```

本机 Windows Docker 29 沿用先前的本地忽略文件 `src/test/resources/docker-java.properties`（`api.version=1.44`）；该文件不提交。本轮引擎未运行时先记录 4 项跳过，启动已安装 Docker Desktop 后再执行完整回归，未修改全局 Docker Context 或 daemon 设置。其他环境需要确认客户端与引擎的 API 兼容性，并检查集成测试零跳过。

AI 测试覆盖 Mock 模型正常排序、字段最小化、超时、不可用、非法 JSON/ID、候选上限、Snowflake ID、无候选、宠物越权/删除/资格、非法输入、缺少配置、开关及 OpenAPI 兼容性。本地 HTTP 测试验证 Spring AI 实际发送协议、读取超时和单次尝试。原 MySQL/Redis Testcontainers 测试必须实际执行，不能只看 Maven 的 BUILD SUCCESS。

真实模型冒烟独立于自动化测试：在隔离开发库准备本人宠物和路线，用有效 JWT 发送一次请求，检查 `mode=MODEL`、ID 属于候选、价格来自数据库且没有订单/库存变化。无可用 API Key 时应记录“未执行”，不能用 Mock 通过代替真实服务验证。本轮不以自动化测试调用收费 API。

后续可按独立需求增加已核实的路线地点、适宠条件等字段，再改进语义匹配与质量评估；生产推广前还需要确定调用配额、并发限制及整体 API 时限。

真实 MySQL 8.4 测试中，保留的 Flyway 10.20.1 会提示数据库高于其已验证的 MySQL 8.1 范围；应结合实际迁移结果判断兼容程度。本轮没有为了消除提示而升级 Flyway，也没有改变既有迁移 SQL。

## 本轮交付与验收记录（2026-11-20）

最终命令 `.\mvnw.cmd clean test` 使用 Java 17.0.17，在 16:55:44 +08:00 完成，退出码 0。核对 Surefire XML，29 个测试类共 129 项，全部通过，失败/错误/跳过均为 0。与 JWT 基线按 `classname#name` 比对，原 88 项全部保留，新增 41 项。

| 测试范围 | 执行 | 失败 | 错误 | 跳过 |
| --- | ---: | ---: | ---: | ---: |
| 原 JWT 与业务基线（含以下真实容器测试） | 88 | 0 | 0 | 0 |
| 其中：ExternalRedisMysqlInventoryIntegrationTest | 4 | 0 | 0 | 0 |
| AiRecommendationContractTest | 16 | 0 | 0 | 0 |
| AiRecommendationModelTest | 18 | 0 | 0 | 0 |
| AiModelConfigurationTest | 4 | 0 | 0 | 0 |
| SpringAiProviderTest | 3 | 0 | 0 | 0 |
| 合计（不重复计算容器子集） | 129 | 0 | 0 | 0 |

真实 MySQL 8.4 容器成功执行原 8 个 Flyway 迁移（包含 JWT `auth_version`），Redis 7.4 隔离容器参与原库存测试。首次全量运行因 Docker Desktop 未启动而跳过 4 项，保留该日志；恢复引擎后的以上结果才是最终验收结果。未连接正式数据库。

TDD 证据：接口合约首轮 10 项中 9 项断言失败；模型首轮 14 项断言失败；实现后 24 项通过，协议和边界覆盖后 33 项通过。独立评审发现模型 Bean 绕过关闭开关、小数 petId 被截断两项，补充 8 项测试，其中 5 项先失败，再完成最小修复；最终 AI 定向 41 项通过，复核无未决发现。没有通过修改原测试、跳过条件或业务库存代码制造成功。

未检测到可用的模型 API Key，**未执行真实收费模型冒烟**。模型协议、请求参数、超时及单次尝试通过本地 HTTP 验证，排序及降级通过 Mock 验证；这不等同于已验证某个真实模型的可用性或推荐质量。

修改文件与依据：

| 文件 | 职责 / 依据 |
| --- | --- |
| [AiRouteRecommendationController.java](../src/main/java/com/nfu/pettravel/ai/AiRouteRecommendationController.java) | 新 JWT 保护入口，复用 ApiResponse |
| [RouteRecommendationRequest.java](../src/main/java/com/nfu/pettravel/ai/RouteRecommendationRequest.java) | 参数约束、局部严格宠物 ID 解析 |
| [RouteRecommendationResponse.java](../src/main/java/com/nfu/pettravel/ai/RouteRecommendationResponse.java) | 结构化状态、原因、数据库路线字段 |
| [AiRouteRecommendationService.java](../src/main/java/com/nfu/pettravel/ai/AiRouteRecommendationService.java) | 归属校验、候选查询、最小字段、ID 白名单、降级 |
| [SpringAiRouteRankingModel.java](../src/main/java/com/nfu/pettravel/ai/SpringAiRouteRankingModel.java) | Prompt 与真实 ChatClient 调用 |
| [AiModelConfiguration.java](../src/main/java/com/nfu/pettravel/ai/AiModelConfiguration.java) | 开关、环境密钥、提供商、HTTP 超时及单次尝试 |
| [AiModelProperties.java](../src/main/java/com/nfu/pettravel/ai/AiModelProperties.java) | 非敏感配置与超时边界 |
| [4 个新增测试类](../src/test/java/com/nfu/pettravel/ai/) | 以上 41 项测试及本机协议服务器 |
| [pom.xml](../pom.xml) | 兼容的依赖版本、Spring AI BOM 和 Springdoc 排除项 |
| [主配置](../src/main/resources/application.yml)、[测试配置](../src/test/resources/application.yml) | 环境变量、默认关闭、敏感日志抑制、测试隔离 |
| [README](../README.md)、本文、[实施计划](superpowers/plans/2026-11-19-ai-route-recommendation.md) | 功能入口、配置、教学调用链和 TDD 记录 |

相对 `dd0df7b` 的业务 Service、Mapper/XML、Lua、迁移、鉴权和 WebSocket 文件均无变更；AI 代码集中在新 `ai` 包。原目录的收藏功能及未提交文件未带入本分支。保持独立分支及 JWT 提交依赖，不自动合并 main。
