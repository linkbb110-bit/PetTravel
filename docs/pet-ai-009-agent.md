# PET-AI-009 智能出行 Agent

## 启动与操作

使用 Java 17 和已有的 MySQL、Redis 本地依赖。Agent 使用场次级预约，测试环境设置 `PETTRAVEL_SESSIONS_BOOKING_MODE=SESSION` 前，应按 PET-008 的场次切换流程初始化并发布场次。配置项的完整名称是 `pettravel.sessions.booking-mode`，也可用 Spring Boot 命令行参数 `--pettravel.sessions.booking-mode=SESSION --spring.flyway.locations=classpath:db/migration,classpath:db/session-cutover`。升级由 Flyway 增量应用 `V20261215.04__create_agent_workflow.sql`。

登录后打开 `/travel/index.html#assistant`，新建或选择对话，展开「规划出行与预约」。先填本人宠物、日期和预算。时间段、地区、活动偏好和知识问题可继续补充。

```text
带豆包在 2027-01-16 9:00–12:00 出行，预算 150 元，地区：青禾公园，偏好：散步，知识：短途出行要准备哪些装备？
```

日期必须明确，范围最多七天。以北京时间解释日期和时段。地区按已发布路线标题匹配。预算是单个场次的人民币金额上限。无法核验的硬性限制会暂停规划并提示换成支持的筛选条件。路线、宠物、时间、价格和余量来自本地业务数据。打开「核对并预约」后需要在弹窗中再点「确认预约」。结果页的订单详情重新查询本人订单，可从详情进入订单列表。用户可以在原会话刷新或恢复任务。

## 职责与架构

```mermaid
flowchart LR
  UI["智能助手页面"] --> API["JWT REST / SSE"]
  API --> Task["AgentWorkflow / AgentStore"]
  Task --> DB["MySQL 任务、步骤、提案"]
  Task --> Plan["AgentPlanner 固定只读流程"]
  Plan --> Pet["本人宠物与资格查询"]
  Plan --> Sessions["可预约场次与冲突筛选"]
  Plan --> Rank["Spring AI 候选排序"]
  Plan --> RAG["现有知识检索与引用校验"]
  UI --> Confirm["显式确认端点"]
  Confirm --> Claim["短事务认领与提案校验"]
  Claim --> Booking["既有 SessionBookingService"]
  Booking --> Redis["场次 Redis 预扣"]
  Booking --> Order["MySQL 订单与库存事务"]
  Confirm --> Recovery["按预分配订单号恢复结果"]
  Recovery --> Order
```

会话和 Chat Memory 继续管理聊天消息及上下文窗口。Agent 的需求参数只在同一任务修订内继承。任务审计保存工具、时序、受控摘要和结果，模型内部推理无持久化入口。Agent 使用现有 ChatClient 对业务候选排序，规划工具由 Java 固定安排。模型输出只允许命中本批已查询的路线与场次组合。活动偏好用于排序，所有可核验业务字段和解释文字都由服务端填充。模型故障或伪造候选时采用服务端排序，RAG 缺少证据时省略引用。

MySQL 保存提案状态和可核对报价。受治理知识只保存引用索引，引用原文走现有带权限的读取接口。会话删除时任务解除会话关联，失去创建新提案与确认资格；已经创建的订单继续从本人订单入口访问。

## ER 图

```mermaid
erDiagram
  SYS_USER ||--o{ AI_ASSISTANT_CONVERSATION : owns
  SYS_USER ||--o{ AI_AGENT_TASK : owns
  AI_ASSISTANT_CONVERSATION o|--o{ AI_AGENT_TASK : groups
  AI_AGENT_TASK ||--o{ AI_AGENT_STEP : audits
  AI_AGENT_TASK ||--o{ AI_AGENT_PROPOSAL : revises
  AI_AGENT_PROPOSAL o|..o| APPOINTMENT_ORDER : reserved_order_id
  AI_AGENT_TASK {
    CHAR id PK
    BIGINT user_id FK
    CHAR conversation_id FK
    CHAR request_key
    INT revision
    VARCHAR state
    JSON requirements
    DATETIME run_until
    DATETIME expires_at
  }
  AI_AGENT_STEP {
    CHAR task_id FK
    INT revision
    INT ordinal
    VARCHAR tool
    VARCHAR outcome
  }
  AI_AGENT_PROPOSAL {
    CHAR id PK
    CHAR task_id FK
    INT revision
    BIGINT pet_id
    BIGINT route_id
    BIGINT session_id
    DECIMAL amount
    JSON snapshot
    CHAR confirm_key
    BIGINT order_id UK
    DATETIME expires_at
  }
```

`order_id` 是预分配关联，认领时订单通常尚未存在。SQL 唯一约束保证该编号只分配给一个提案。业务订单主键保证最多写入一次。提案业务 ID 保存查询快照，确认时从现有业务表重新校验。

## 状态机

```mermaid
stateDiagram-v2
  [*] --> PLANNING
  PLANNING --> NEEDS_INPUT: 参数缺失或无候选
  PLANNING --> AWAITING_CONFIRMATION: 生成报价
  PLANNING --> FAILED: 执行失败或租约超时
  NEEDS_INPUT --> PLANNING: 补充并递增修订号
  AWAITING_CONFIRMATION --> PLANNING: 旧提案撤销后重新规划
  AWAITING_CONFIRMATION --> CONFIRMING: 短事务认领
  AWAITING_CONFIRMATION --> FAILED: 提案过期
  CONFIRMING --> BOOKED: 查到已提交订单
  CONFIRMING --> FAILED: 已终止或过期且订单不存在
  FAILED --> PLANNING: 用户重新规划
  PLANNING --> CANCELLED: 用户撤销
  NEEDS_INPUT --> CANCELLED: 用户撤销
  AWAITING_CONFIRMATION --> CANCELLED: 用户撤销
  PLANNING --> EXPIRED: 任务过期
```

提案从 `OFFERED` 进入 `CLAIMED`、`REVOKED` 或 `EXPIRED`。已认领提案在证明订单存在后进入 `BOOKED`，在确认尝试终止且查不到订单时进入 `STALE`。任务最长保留一天的可执行资格；方案可确认五分钟，实际预约仍受场次截止和到期约束。四个有界规划工作线程和 30 秒持久化租约限制并发。独立 SSE 订阅池最多六条连接，单次订阅最多约 32 秒。过期判断使用 MySQL UTC，场次及历史订单继续使用原有业务时钟。

## 工具与确认时序

```mermaid
sequenceDiagram
  participant U as 已登录用户
  participant A as Agent API
  participant P as 只读规划器
  participant M as MySQL
  participant R as Redis
  U->>A: 提交需求及任务请求标识
  A->>M: 校验会话归属并创建任务修订
  A-->>U: 返回任务 ID
  U->>A: SSE 订阅任务
  A->>P: 按顺序规划
  P->>M: 本人宠物、资质、可预约场次和重叠时段
  P-->>A: 候选白名单排序与可核对引用
  A->>M: 保存步骤和提案快照
  A-->>U: SSE 推送已持久化方案
  U->>A: 核对后确认宠物、场次、价格及修订
  A->>M: 锁任务并认领提案，保存幂等键与唯一订单号
  M-->>A: 提交认领
  A->>R: 当次预约预扣
  A->>M: 锁任务、宠物、路线及场次
  A->>M: 重验授权、价格、时间及库存，写订单和补偿任务
  M-->>A: 提交预约
  A->>R: 按既有机制确认预留
  A->>M: 查实际订单并回填任务状态
  A-->>U: 返回已创建的预约单
```

## 关键代码

1. `AgentRequirements.extract` 将可识别的文字转成有限的结构参数。宠物 ID 只能由 JWT 当前用户的宠物档案解析。字段不完整时返回待补充。
2. `AgentSteps.execute` 用枚举限定可执行工具，拒绝重复工具，检查线程中断及时间预算。每个步骤只在持久化修订有效时写入。SSE 从数据库读取步骤，客户端连接状态不作为工具成功依据。
3. `AgentPlanner.plan` 将宠物资格与预算、出发日期、时段、地区传入已有场次查询。资格由推荐服务复用，宠物时间冲突沿用已有半开区间判断，库存来自场次快照。
4. `AgentStore.issue` 持有任务锁，持久化同一修订的唯一提案及服务端快照。该路径没有调用预约服务。
5. `AgentConfirmation.claim` 短事务检查登录人、任务与提案、宠物和场次、金钱金额、过期时间，记录请求键及订单号。相同请求可以读取确认结果。不同请求键已认领时返回冲突。
6. `SessionBookingService.bookConfirmed` 在短事务提交后运行，沿用 Redis 预扣及既有失败补偿。MySQL 持锁顺序是任务、宠物、路线、场次。预约事务在场次锁内再次检查任务授权、金额和时段，再执行扣库存、写订单与补偿任务。
7. `AgentConfirmation.recover` 核对真实订单的编号、本人、场次和价格。订单已提交时补记成功；超时且无订单时关闭旧授权，应重新生成提案并明确确认。旧执行者在锁内校验时会被挡住，Redis 残留交由原有库存恢复任务处理。
8. `AgentEvents.stream` 以请求中验证的身份订阅任务，在超时、连接断开或终止状态下释放资源。已确认订单详情通过 `GET /api/order/{orderId}` 按当前用户查询。

## HTTP 接口

以下接口前缀为 `/api/ai/assistant/conversations/{conversation}/agent/tasks`。接口使用 JWT，任务及订单编号以字符串传输。

| 方法与路径 | 行为 |
|---|---|
| POST 前缀 | 提交 `requestId`、`goal`，创建或重放相同任务 |
| GET 前缀 | 查询该会话近期任务 |
| GET `/{id}` | 获取步骤、提案及真实订单恢复结果 |
| GET `/{id}/events` | SSE `started`、`agent`、`error`、`done` |
| POST `/{id}/revise` | 提交 `revision`、`clarification`，可选本人 `petId` |
| POST `/{id}/cancel` | 提交 `revision`，撤销待处理任务及提案 |
| POST `/{id}/confirm` | 提交 `requestId`、`proposalId`、`revision`、`petId`、`sessionId`、`amount` |

## 修改范围与阶段提交

| 阶段 | 修改范围 | 本地提交 |
|---|---|---|
| A | `db/migration/V20261215.04__create_agent_workflow.sql`、`AgentTypes`、`AgentStore`、迁移测试 | `56b6567` |
| B | `AgentRequirements`、`AgentPlanner`、`AgentSteps`、既有推荐与场次查询 | `df34260` |
| C | `AgentWorkflow`、`AgentController`、提案快照与权限测试 | `2c73fcd` |
| D | `AgentConfirmation`、现有场次预约的锁内授权与确认回归 | `d5b0c17` |
| E | `AgentEvents`、本人订单详情、`static/travel/agent.js` 及助手页面 | `df97762` |
| F | 本报告、授权竞争与恢复测试、浏览器脚本及补充需求解析 | `test(agent): verify workflow, recovery and local delivery` |

## 验收结果

| 范围 | 实际结果 |
|---|---|
| Java 17 Maven 全量 | 394 项通过，失败、错误、跳过均为 0 |
| 原有回归 | 逐项比对保留 378 个基线测试，含 121 项容器用例 |
| 实际容器 | 130 项执行，包含 MySQL 8.4、Redis 7.4 与 Qdrant 1.16.3 |
| 前端与评测脚本 | 15 项通过 |
| 桌面端 1440×900 与移动端 390×844 | SSE、知识引用、明确确认、订单详情、MySQL 与 Redis 库存一致 |
| 应用重启 | 新应用实例恢复已落单任务，两笔隔离测试订单仍可查 |
| 模型验收 | 本机协议替身验证非法场次回退和引用校验，真实厂商验收待办 |

TDD 的迁移测试先观察到旧版本缺少三张 Agent 表，确认测试先观察到缺少确认端点，随后通过真实容器验证。并发测试在 MySQL 行锁等待期间调整场次价格，验证拒绝落单及 Redis 恢复；两次并发确认、确认与撤销竞争均只允许一次实际写单。库存变化、金额篡改、异主确认及过期提案被拒绝。首次浏览器演练暴露测试脚本对会话切换的等待不足，修正后完成两种视口与重启复验。

## 验证方式与外部待办

在 Java 17 下执行 `./mvnw.cmd -o -B -ntp clean package`。本机 Docker 与 Testcontainers 使用环境提供的 Docker API 兼容参数 `JAVA_TOOL_OPTIONS=-Dapi.version=1.44`。前端及评测测试运行 `node --test scripts/assistant-web.test.mjs scripts/knowledge-web.test.mjs scripts/ai-acceptance-proxy.test.mjs scripts/agent-web.test.mjs`。

浏览器验收从 Maven 打包结果启动应用，使用隔离 MySQL 与 Redis、本机 Chrome 及本地 Chat/Embedding 协议替身。通过 PowerShell 7.4+ 运行 `scripts/rehearse-assistant-browser.ps1 -Agent -Jar <JAR> -EvidenceDirectory <目录> -BrowserRuntime <Playwright目录>`，按桌面、手机、应用重启三个场景验证。

- 真实厂商的计划质量、候选排序及非确定性响应继续待验收。本地替身只覆盖链路与可重现的故障。天气、地图、景区实时规则等待可信数据源。
- MVP 规划器只识别明确日期、时段、金额和本人宠物。地区是标题匹配，活动偏好只影响已筛选候选的排序。复杂相对日期和业务数据未描述的限制仍需用户澄清。
- 规划进程丢失时通过任务查询识别过期租约，用户可以重新规划；恢复不会自动重放可能已经发送的生成请求。确认失败后需要新提案，旧修订保留用于审计。
- 任务、步骤与快照当前暂无清理调度。部署前应结合留存规范确定删除策略、运营告警及容量规划。

## 专项面试复习题

1. Conversation、Chat Memory、Agent Task 和订单各自承担什么职责？
2. 为什么建议用有限状态机约束含写操作的 Agent？
3. 为什么模型只能在路线和场次的组合白名单内排序？
4. 规则降级怎样保持与模型路径相同的业务约束？
5. 工具调用结果为什么需要带修订号和序号？
6. 整体超时与单工具超时分别防止什么故障？
7. 为什么显式用户 ID 比异步线程中的 ThreadLocal 更可靠？
8. 工具没有收到用户提交的 userId 时，如何验证宠物归属？
9. 为什么提案中的库存只能标为快照？
10. 提案有效期、预约截止时间和支付窗口有何差异？
11. 什么是 Human-in-the-Loop？自然语言能充当最终授权吗？
12. 为什么 Redis 预扣以前需要持久化唯一预分配订单号？
13. 同一个幂等键携带不同请求参数时怎样处理？
14. 取消和确认并发时，哪个行锁决定谁获胜？
15. 为什么锁外价格查询无法替代锁内价格校验？
16. MySQL 已提交而 Agent 写状态失败时如何恢复？
17. 进程中断且查询不到订单时，什么机制阻止旧执行者继续落单？
18. 订单创建失败后为什么由既有库存补偿负责恢复预留？
19. SSE 断开与取消任务为何是两个不同的事件？
20. 知识权限变化后，历史引用怎样保留可审计性并防止原文泄露？
