# PET-AI-003：只读业务 Tool Calling

基于 PET-AI-002 `1dd25e6`，独立分支 `codex/pet-ai-003-readonly-tools`，保留 `2081259` 与 JWT `dd0df7b` 依赖。Java17、Boot3.5.16、Spring AI1.1.8不变。无新依赖、数据库迁移或中间件。

## API 与复用

保留 `POST /api/ai/routes/recommend`。新增 `POST /api/ai/routes/recommend/tools`，同样经过JWT动态鉴权，使用原请求DTO和ApiResponse/RouteRecommendationResponse：

```json
{"budget":100,"petId":"本人宠物的真实ID","requirements":"想带宠物轻松出游，优先便宜的路线"}
```

共用原Service中的宠物归属/疫苗校验、真实路线候选查询、最终JSON/ID白名单与规则降级。提取为方法后原推荐流程保持不变。工具入口首次查库只作访问控制、20条上限及降级准备，不把这些路线或宠物资料预先放进模型Prompt。模型要获取资料，必须实际请求工具。

工具接口推荐成功仍是mode=MODEL。只有调用过路线工具，且最终ID属于本次工具实际返回的集合，才允许这个状态。模型未调用工具、只读宠物却不查路线时，返回明确RULE_FALLBACK/MODEL_UNAVAILABLE。不能把模型猜中某个ID当作工具成功。

## 框架机制与有限循环

使用Spring AI 1.1.8的 `@Tool`、`ToolCallbacks.from(...)`、`ChatClient`、`ToolCallingChatOptions`、`DefaultToolCallingManager`。每个请求创建自己的两个回调，不注册全局ToolCallback bean。模型内部自动执行关闭，由Java检查tool_calls后调用Spring AI管理器执行，再将它生成的conversationHistory传入下一次ChatClient请求。

选择显式有限循环，是为了统一检查工具名称、参数、调用ID、调用预算和总截止时间。未自行实现模型协议或方法反射，也没有引入Agent框架。

| 工具 | 模型参数 | 后端行为 | 返回字段 |
| --- | --- | --- | --- |
| getMyPetInfo | petId，正整数字符串，必须等于本次请求宠物 | 用服务端userId+petId+is_deleted=0再次查库，检查疫苗资格 | breed、ageMonths、vaccineStatus、selfReportedTags |
| searchAvailableRoutes | budget，非负普通十进制字符串，最多两位小数，不超过请求预算 | 查询上线、未删、正路线余量、价格在预算内的路线；与初始20条边界相交 | routeId字符串、title、price |

没有userId、SQL、订单或库存操作参数。模型不能指定表、列、WHERE、排序、limit或调用任意Service。严格拒绝额外字段、重复JSON字段、非字符串参数、超长参数、未知工具、非法/重复call ID。工具内还会独立检查身份上下文、ID、预算、次数与截止时间。

最初候选按价格、ID排序最多20条。后续工具可收窄预算，累计提供给模型的路线ID最多20个。最终最多3条，标题与价格由工具查询得到的Java记录回填，模型自由文本不进入返回。候选是查询时快照，不作未来库存保证。

## 完整时序

```mermaid
sequenceDiagram
    participant U as 用户
    participant J as JWT拦截器
    participant S as 工具推荐Service
    participant M as 模型/本机Mock
    participant T as Spring AI工具管理器
    participant D as Mapper/MySQL
    U->>J: POST /recommend/tools + JWT
    J->>D: 当前账号状态、角色、auth_version
    J->>S: 已验证身份 + DTO
    S->>S: 捕获userId，建立有截止时间的服务端会话
    S->>D: 本人宠物预检查、20条降级候选
    S->>M: 用户JSON + 仅两个工具定义
    M-->>S: tool_calls（名称、参数、call ID）
    S->>S: 校验允许列表、参数、次数、剩余时间
    S->>T: executeToolCalls(Prompt, ChatResponse)
    T->>D: @Tool按ToolContext中的身份执行SELECT
    D-->>T: 必要宠物字段/真实路线
    T-->>S: assistant + tool messages
    S->>M: 历史消息 + 工具返回数据
    M-->>S: 结构化routeIds
    S->>S: 验证ID属于本次工具结果，回填DB字段
    S-->>U: MODEL / 明确规则降级 / 受控错误
```

## 身份与线程隔离

JWT只在进入业务方法的线程上提供UserContext。Service立即捕获已验证的userId，再将它放进本次请求私有的AiToolSession，交给受控工作线程。工作线程不复制、不读取登录ThreadLocal。工具的ToolContext仅持有这个服务端对象；Spring AI不会把它放进工具JSON Schema或模型HTTP请求。

session不是模型参数，模型不能通过JSON中的userId创建或替换它。调用别人的、已删除的或不存在的请求宠物在模型执行前统一404。模型在工具中改petId或加入userId则中止工具流程并安全降级，不能读取其他宠物；即便是同一用户名下的另一只宠物，本次也只允许请求选中的那只。

工具不查sys_user，不读取密码、JWT或认证密钥；模型客户端的Key仍由服务端环境变量PETTRAVEL_AI_API_KEY配置。返回DTO不含名字、头像、主人ID等私人字段。模型输入/参数/原始结果/异常正文不写日志，也不把底层SQL异常发送给模型。

## 次数、时间和故障边界

- 最多3次模型请求、4次工具调用；超出限制时不执行下一批工具。重复call ID作为重放拒绝。
- 工具参数最多2048字符，最终模型输出上限沿用4096字符；最多20条路线、3条结果。
- 从提交工作项开始，整体业务流程使用PETTRAVEL_AI_REQUEST_TIMEOUT（默认10s，原有配置范围10ms..30s）。前置JWT数据库验证不计入这个预算。
- 执行器固定4个工作线程、无排队；忙时立即503/AI_UNAVAILABLE（50301）。调用方截止后关闭会话并cancel(true)，不等待无限循环。
- 生产HTTP使用PET-AI-002的JDK传输，每次预算取read-timeout、request-timeout与会话剩余时间的最小值；不重试或跟随重定向。
- 每次查库有只读事务和2秒查询超时，不在模型等待期间持有数据库事务。工具查询返回后再次检查会话，超时/取消后不再提供结果或继续调用模型。

数据库驱动或自定义ChatModel可能不响应线程中断/查询超时，Java不能强制杀死这类调用。调用方仍按预算返回，最多4个工作线程被占用，后续请求被拒绝；需排查底层服务。不能声称cancel就证明所有底层工作立即停止。这里没有增加后台补偿、写库存或自动重试。

有已验证候选时，超时返回RULE_FALLBACK/MODEL_TIMEOUT；模型/工具错误、未知工具、预算限制或无工具使用MODEL_UNAVAILABLE；最终JSON/ID不合法为INVALID_RESPONSE。尚未准备好可验证降级候选时使用受控503，避免把查库失败伪装成无候选。缺模型配置沿用NOT_CONFIGURED。

NO_CANDIDATES表示初始查询无路线，或模型工具所选的更窄预算实际无结果；后者不表示整个系统在原预算下都没有路线。降级仍按原请求候选中价格/ID排序取前3条，不承诺满足未建模的自然语言条件。

## TDD 与验证记录

先在独立worktree运行原139项基线，全部通过，真实MySQL/Redis4项实际执行。新增接口26项首次RED：25项断言失败、0执行错误，JWT拦截已有效。

首轮实现同时回归旧推荐接口，60项中59项通过；循环测试重复使用同一个call ID，被系统提前安全拒绝。修正循环夹具为不同call ID，并新增独立重放测试。补充累计次数、慢工具取消、双用户并发隔离后，30项工具Mock测试全部通过。

AiToolProtocolTest使用真实OpenAiChatModel/ChatClient连接本机临时HTTP服务，实际发送2个工具定义，接收tool_calls，再提交含pet-1/routes-1两个tool_call_id的tool messages，最后返回数据库路线。验证身份会话/私有字段/密钥没有进入HTTP载荷。它不是收费模型测试。

首次定向验收：全部82项AI测试通过（原51+新30+本机协议1），零失败/错误/跳过。

独立评审发现1项Important（首次宠物查询忽略中断后仍可能启动下一条SQL）和1项Minor（慢响应体截止早于总截止时超时原因误分类）。分别增加测试，均先得到1项断言失败、0执行错误的RED；在初始查询之间增加会话检查，并为每轮模型调用保留原网关的超时原因转换后，两项复核关闭。最终新增测试为31项Mock工具测试+2项本机协议测试，共33项，定向全通过。最终完整回归统计见本轮交付记录。

## 修改文件与初学者导读

| 文件 | 阅读重点 |
| --- | --- |
| [AiRouteRecommendationController](../src/main/java/com/nfu/pettravel/ai/AiRouteRecommendationController.java) | 新入口仍使用同一个DTO，先由JWT拦截器验证 |
| [AiToolRecommendationService](../src/main/java/com/nfu/pettravel/ai/AiToolRecommendationService.java) | 有限循环相当于“问模型→执行它选中的允许工具→带结果再问”，不是让模型直接操作数据库 |
| [AiToolSession](../src/main/java/com/nfu/pettravel/ai/AiToolSession.java) | 每次请求自己的身份、计数、截止时间和已发出路线记录，不能混用不同用户 |
| [AiReadOnlyTools](../src/main/java/com/nfu/pettravel/ai/AiReadOnlyTools.java) | @Tool把普通Java方法变成模型可选择的能力；真正权限检查仍是Java条件 |
| [AiRouteRecommendationService](../src/main/java/com/nfu/pettravel/ai/AiRouteRecommendationService.java) | 复用原查询、输出校验、降级，不重写预约业务 |
| [AiModelConfiguration](../src/main/java/com/nfu/pettravel/ai/AiModelConfiguration.java) | HTTP每轮使用剩余预算；旧入口保留原预算 |
| [ErrorCode](../src/main/java/com/nfu/pettravel/common/ErrorCode.java) | 新50301表示工具推荐暂不可用 |
| [AiToolCallingTest](../src/test/java/com/nfu/pettravel/ai/AiToolCallingTest.java)、[AiToolProtocolTest](../src/test/java/com/nfu/pettravel/ai/AiToolProtocolTest.java) | Mock权限/边界及真实框架的本机工具协议 |
| 本文、README、[计划](superpowers/plans/2026-11-21-readonly-tools.md) | 时序、限制和验收证据 |

对初学者来说，模型返回的tool_calls只是“想调用哪个函数、传什么参数”的请求。Spring AI负责识别工具签名、序列化结果和构造工具消息；Java负责允许哪些工具、谁能读哪些数据、何时停止，以及最后答案是否真实。一个看起来像JSON的模型回答并不等于数据库事实，所以最终仍要白名单核对。

## 真实提供商后续联调与遗留问题

本轮未检测到有效API Key，**未执行真实模型Tool Calling**。已验证的是Spring AI框架、Mock模型和本机OpenAI兼容协议；不能声称某个实际提供商已正确选用或执行工具。

后续在PET-AI-002说明的隔离开发库/Redis中准备本人宠物和路线，安全注入Key并配置支持工具的模型：

1. 先执行最小模型请求，确认地址、模型、凭据和费用配置有效。不可把普通Chat Completion成功当作支持工具的证据。
2. 用有效JWT向新 `/api/ai/routes/recommend/tools` 发送一次请求，需求明确请模型查询宠物和路线。旧ai-provider-smoke.ps1仍访问旧入口，它通过不能充当本轮验收。
3. 仅对DefaultToolCallingManager类启用受控工具名称调试，确认getMyPetInfo/searchAvailableRoutes的实际调用；不要开启HTTP正文、Prompt或工具参数日志。检查MODEL响应以及每个ID/标题/价格与冻结开发库快照一致。
4. 对照订单/库存前后快照，确认无写入。记录实际配置模型、各轮耗时和服务方可得用量；本机Mock用量不是真实消耗。
5. 在本机代理或假服务中验证429、5xx、超时与非法tool_calls；避免对收费提供商反复故障注入。明确记录实际调用过哪些工具，未调用的工具不能标为真实通过。

仍不支持地点、日期/场次、适宠能力保证或自动下单。真实模型选择工具的稳定性、参数兼容性、推荐质量、生产配额/并发容量和驱动取消行为仍需独立评估。分支不推送、不合并main，原目录收藏WIP不进入本分支。

框架依据：[Spring AI 1.1 tools](https://docs.spring.io/spring-ai/reference/1.1/api/tools.html)、[v1.1.8工具管理器](https://github.com/spring-projects/spring-ai/blob/v1.1.8/spring-ai-model/src/main/java/org/springframework/ai/model/tool/DefaultToolCallingManager.java)。

## 最终交付记录（2026-11-22）

`.\mvnw.cmd clean test`于00:12:29 +08:00完成，退出0，用时2分07秒。Surefire XML共32个测试类，逐项按classname#name与1dd25e6基线归档比对，原139项全部保留、缺失0项、新增33项。

| 范围 | 执行 | 失败 | 错误 | 跳过 |
| --- | ---: | ---: | ---: | ---: |
| PET-AI-002原基线 | 139 | 0 | 0 | 0 |
| AiToolCallingTest | 31 | 0 | 0 | 0 |
| AiToolProtocolTest | 2 | 0 | 0 | 0 |
| 合计 | 172 | 0 | 0 | 0 |
| 其中真实MySQL/Redis（已计入基线） | 4 | 0 | 0 | 0 |

真实MySQL8.4隔离容器执行原8个Flyway迁移成功，Redis7.4参与原库存集成测试；未访问正式数据库。没有改动原139项测试断言、跳过条件或依赖版本。预约/订单Service、Mapper/XML、Lua、迁移、JWT及WebSocket文件相对基线均无修改。

独立评审的Important/Minor均经RED→修复→GREEN→复核关闭。没有有效Key，真实提供商Tool Calling状态仍是NOT_EXECUTED_NO_API_KEY，无真实模型成功记录或实际Token消耗可报告。原目录收藏WIP未带入。
