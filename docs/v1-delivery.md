# PetTravel V1.0 交付说明

## 产品范围

| 业务 | 入口与职责 |
|---|---|
| 预约交易 | 路线和场次、独立库存、订单快照、模拟支付 Webhook、退款与库存补偿 |
| 智能出行 | 多轮对话、SSE、只读工具、带来源的知识问答、受确认约束的预约提案 |
| 运营 | 实际交易账本统计、用户与宠物查询、审核、动态撤权、场次、核销与敏感操作审计 |
| 售后 | 本人订单、支付和退款查询、持久工单、处理结果与工具调用审计 |
| 会员 | 收藏、资料、私有资质附件、出行提醒、签到凭证、已履约评价 |
| 本地交付 | 独立 Compose、Flyway、CI、演示账号初始化、健康检查、备份恢复流程 |

## 系统架构

```mermaid
flowchart LR
  User["用户端与运营端"] --> MVC["Spring MVC / JWT / SSE"]
  MVC --> Member["会员与运营"]
  MVC --> Booking["预约、交易与补偿"]
  MVC --> AI["Spring AI 助手、客服与 Agent"]
  AI --> Booking
  AI --> Vector["Qdrant 知识索引"]
  Member --> Files["私有本地附件"]
  Member --> DB["MySQL 权威数据"]
  Booking --> DB
  Booking --> Redis["Redis 场次库存与 AI 配额"]
  Booking <--> Simulator["本地模拟支付与签名 Webhook"]
  AI --> DB
```

```mermaid
erDiagram
  SYS_USER ||--o{ PET_INFO : owns
  SYS_USER ||--o{ USER_FAVORITE : keeps
  CAMP_ROUTE ||--o{ USER_FAVORITE : saved
  CAMP_ROUTE ||--o{ ROUTE_SESSION : schedules
  ROUTE_SESSION o|--o{ APPOINTMENT_ORDER : booked_for
  PET_INFO ||--o{ APPOINTMENT_ORDER : attends
  PET_INFO ||--o| PET_QUALIFICATION : reviewed
  MEMBER_FILE o|--o{ PET_QUALIFICATION : evidence
  APPOINTMENT_ORDER ||--o{ PAYMENT_ATTEMPT : has
  PAYMENT_ATTEMPT ||--o{ REFUND_ORDER : refunded_by
  APPOINTMENT_ORDER ||--o| APPOINTMENT_CHECKIN : completes
  APPOINTMENT_ORDER ||--o| ROUTE_REVIEW : evaluates
  APPOINTMENT_ORDER ||--o{ MEMBER_NOTICE : reminds
  SYS_USER ||--o{ SUPPORT_TICKET : writes
  AI_AGENT_TASK ||--o{ AI_AGENT_PROPOSAL : offers
  AI_AGENT_PROPOSAL o|..o| APPOINTMENT_ORDER : reserved_id
```

```mermaid
sequenceDiagram
  participant U as 用户
  participant A as ACL / JWT
  participant B as 预约交易服务
  participant R as Redis
  participant M as MySQL
  participant G as 模拟支付网关
  U->>A: 选场次或明确确认 Agent 提案
  A->>B: 可信身份、宠物、场次
  B->>R: 预扣对应场次
  B->>M: 持锁复核后创建订单
  U->>G: 模拟收银台确认
  G->>B: 签名 Webhook
  B->>M: 幂等验付并更新订单
  alt 正常履约
    U->>B: 提供凭证，由运营核销
    B->>M: 持锁完成并写核销审计
  else 审核退款
    B->>G: 原交易标识发起退款
    G->>B: 退款到账事实
    B->>M: 终态与持久化释放任务
    B->>R: 幂等恢复场次库存
  end
```

## 接口入口

| 前缀 | 用途 |
|---|---|
| `/api/user`、`/api/member/profile` | 登录注册、本人资料及密码 |
| `/api/pets`、`/api/member/files` | 本人档案、资质提交及私有附件 |
| `/api/route`、`/api/sessions`、`/api/favorites` | 选场、传统预约、收藏 |
| `/api/order`、`/api/orders` | 本人订单、支付账本、退款进度 |
| `/api/member/notices`、`/api/member/orders` | 提醒、签到码、评价 |
| `/api/support/tickets`、`/api/admin/support` | 工单与客服统计 |
| `/api/admin/operations`、`/api/admin/routes` | 运营、角色、资质、工作台、场次 |
| `/api/ai/assistant`、`/api/ai/knowledge` | 助手、Agent、知识及引用 |

## 阅读顺序

1. `SessionBookingService.book` 与 `SessionBookingTransactionService`。看 Redis 预扣与 MySQL 锁内校验怎样衔接事务提交后的补偿。前端余量只用于展示。
2. `PaymentWebhookController`、`PaymentLedger` 与 `RefundLedger`。理解签名事件、ACK、幂等键、支付事实和订单状态的不同边界。
3. `AgentConfirmation.claim` 与 `recover`。预分配订单号在真正落单前提交，重试可定位最终业务结果。
4. `TokenAuthenticationService`、`OperationsService.updateUser`。每次请求核对当前数据库角色，角色与状态变更通过现有版本字段使旧 Token 失效。
5. `PetQualifications.review`、`CheckinService.redeem` 和 `MemberJourney.review`。用行锁、版本号和唯一键分别控制审核版本、核销重放与评价归属。
6. `SupportAssistant.answer`、`AiRequestLimits`、`AgentSteps`。售后回答使用服务端的本人数据；推理配额、步数和输出预算限制资源消耗。

用户界面与部署分别见 [操作手册](v1-manual.md) 和 [部署说明](v1-deployment.md)。

## 分阶段提交

| 阶段 | 提交 |
|---|---|
| PET-AI-009 Agent | `94132c8`（复用已验收基线） |
| PET-AI-010 客服与 AI 管理 | `0a1a3a8` |
| PET-010 运营后台 | `9633c97` |
| PET-011 用户闭环 | `a19edba` |
| PET-012 部署与产品化 | `67b4fed` |
| PET-013 最终验收 | 本地标签 `v1.0.0` 所指提交 |

## 验收过程

客服、运营和会员迁移均先在各自上一版本的真实 MySQL 库复现缺失结构，再核验增量迁移。首轮全量旧路线压测在后台对账启动时收到 `INVENTORY_BUSY`。测试固定后台任务时点后继续运行原有千请求及库存断言，另在真实 Redis 显式持有对账锁，确认预约拒绝且未写入订单。生产对账及恢复策略保持原有配置。

浏览器验证中核销及人工客服分别由另一端写入；用户端通过刷新订单和刷新工单获取当前状态。SSE 异步重派发的配额问题通过一个失败用例复现，再限制计数到初始 Servlet 请求。

## 验收结果

| 验收范围 | 结果 |
|---|---|
| Java 17 全量回归 | 399 项通过，失败、错误、跳过均为 0 |
| 容器集成 | 133 项实际运行，覆盖 MySQL 8.4、Redis 7.4 和 Qdrant 1.16.3 |
| 前端及评测脚本 | 15 项通过 |
| 独立 Compose | 五项服务就绪，Flyway 完成空库迁移并生成演示数据 |
| Chrome 浏览器验收 | 桌面运营 1440×900，移动用户 390×844。真实场次、宠物审核、传统和 Agent 预约、模拟支付、核销评价、退款恢复及客服回复均通过 |
| 安全及恢复 | 异主订单与附件拒绝、普通用户 403、带引号用户搜索、工单文本安全渲染、AI 429 配额；重启后保留履约、退款和场次库存 |

验收脚本为 `scripts/rehearse-v1-browser.cjs`。使用生成的隔离项目环境文件作为首个参数，第二个参数为证据目录，`restart` 为持久性复验模式。容器与有界的浏览器运行时分别执行。付款、回调与退款使用本地模拟渠道的持久化账本；Java 业务、数据库和缓存实际执行。移动端导航溢出修复后重新打包，并在最终样式下复验浏览器链路。

## 已知范围边界

生产厂商模型、真实商户支付、外部 OSS 及其凭据由未来独立验收覆盖。本地演示使用模拟渠道和确定性模型路径。出行提醒在打开消息页时物化为持久记录。暂未建设跨节点推送和通知中心的外部通道。名额、金额和履约状态由原有业务服务及数据库核验。

附件以 JPEG 或 PNG 解码重编码，访问限本人或已关联审核材料的管理员。数据库写入结果不明时可留有未登记文件，归档前需要单独核对。管理员统计以应用的当前 MySQL 业务账本为数据源，历史演示支付订单没有网关收款流水。
