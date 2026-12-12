# PET-009A 交易领域技术设计

基线 `fcb728c`，开发分支 `codex/pet-009-payments`。状态为待评审。本阶段交付设计、验证和本地文档，下面的新表、API 和支付规则均为拟议内容。 [场次模式切换隔离演练](pet-009-cutover-rehearsal.md)

## 基线证据

| 链路 | 现状 | 对交易设计的约束 |
| --- | --- | --- |
| 路线预约 | [BookingTransactionServiceImpl#createBooking](../src/main/java/com/nfu/pettravel/service/impl/BookingTransactionServiceImpl.java) 扣路线库存，并插入待付订单和确认任务。旧路线订单没有成交金额快照。 | 交易金额须从新订单成交快照获取。历史路线当前售价不能作为原订单金额。 |
| 场次预约 | [SessionBookingTransactionService#createBooking](../src/main/java/com/nfu/pettravel/service/SessionBookingTransactionService.java) 按宠物、路线、场次加锁，按场次定价并保存时间与名称快照。 | 保留原锁序和扣减方式，新增截止时间与快照一同写入。 |
| 演示支付 | [AppointmentOrderServiceImpl#pay](../src/main/java/com/nfu/pettravel/service/impl/AppointmentOrderServiceImpl.java) 先锁本人订单，再取时。 [AppointmentOrderMapper.xml](../src/main/resources/mapper/AppointmentOrderMapper.xml) 使用状态和创建时间条件更新。 | 保留锁后取时，以及截止相等即逾期。现有 `PAID` 不能作为外部扣款凭据。 |
| 定时关单 | [OrderTimeoutTask#cancelTimeoutOrders](../src/main/java/com/nfu/pettravel/task/OrderTimeoutTask.java) 以当前配置换算创建时间上界，扫描并关单。 | 新订单查询持久化截止，历史待付另走兼容查询。网关模式在确认外部结果后才最终关单。 |
| 取消与库存 | [OrderCancellationTransactionService](../src/main/java/com/nfu/pettravel/service/impl/OrderCancellationTransactionService.java) 赢得订单 CAS 后回补对应 MySQL 库存并记录释放任务。场次先锁场次再更新订单。 [OrderCancellationService](../src/main/java/com/nfu/pettravel/service/OrderCancellationService.java) 在提交后恢复 Redis。 | 复用按 `session_id` 路由的库存释放与持久任务。事务回滚或重复回调不能释放名额。 |

## 需要确认的五项业务决策

| 编号 | 建议决策 | 后果与权衡 |
| --- | --- | --- |
| D1 · 截止与历史兼容 | 所有新订单在创建事务内锁定 UTC 整秒截止。场次截止上限为出发时刻。历史记录保持 NULL。历史待付按经运维核实并固定的原时区与窗口执行旧规则，无可核实策略时先暂停历史待付自动处理并列人工清单。切换到网关时，原待付只作查询、取消和关单，若需要重新支付则按当前真实价格重新预约。 | 不重算既有新订单，不补写猜测的历史时间和金额。若有旧待付场次需要原价继续支付，须先确认其可信截止证据，并单独批准迁移口径。 |
| D2 · 支付与关单竞争 | 主动取消和自动关单先持久化意图，阻止发起新支付。无已发出或可能发出的交易时可事务内关闭。有外部交易时，取得可信的不可再支付证明后才关闭并释放。已证实在截止前付款、订单仍待付时，支付可胜过未完成的关单意图。 | 外部结果未知时会继续占用名额。用户看到处理中，定时查单超时转人工，不能一律按失败释放。 |
| D3 · 迟到付款 | 以可信渠道的实际扣款时间判定。超期扣款、已关闭订单到账、同一订单的第二笔实际扣款全部记入流水和异常记录。身份、原单和钱款都可核对时执行幂等整笔退款。证据有冲突或金额不匹配时转人工。已关闭订单绝不恢复履约。 | 有效扣款都能对账追踪。已释放名额的订单不会再次释放。超期扣款且名额尚在的订单，退款确认后再关闭并释放。 |
| D4 · 已支付订单的退款和库存 | 用户可申请整单退款。已付、尚未履约且可信出发时刻在未来时才准审核通过。审核通过后冻结履约，原渠道确认退款成功后，订单状态、任务和 MySQL 库存一并提交。已履约、旧演示支付或缺少可信条件的请求转人工咨询或拒绝渠道退款。 | 退款未知继续冻结履约与占位，到出发仍未知则升级人工。只有查明退款最终失败且资金未退回，才允许管理员在场次尚未出发、其他规则仍满足时审计解冻。审核与履约使用订单锁，履约先完成则本期不能批准渠道退款。 |
| D5 · 零元订单 | 新订单成交金额为零时走显式零元确认，账本标注 `FREE` 来源。零元记录无第三方交易号、不调用网关。符合退订条件的零元单通过独立无资金取消流程释放库存。 | 已有场次允许零元定价，这条规则保留合法预约。界面区分零元确认和现金收款。 |

保护历史成交额的原则是采用当时已保存的可靠快照。历史记录无付款流水时，界面显示历史演示订单，运营也不得从订单状态倒推出外部资金。下文以 D1–D5 获批准为前提。

## A · 持久化与状态机

### 时间、金额与索引

- 新增 `appointment_order.payment_deadline_at_utc DATETIME(0) NULL`，以及可空 `payment_policy`、`close_reason` 和 `applied_payment_id`。历史 `payment_policy=NULL` 表示 PET-009 前的订单，新订单固定保存 `DEMO`、`GATEWAY` 或 `FREE`，用于区分即使已有新截止时间的演示单。现有枚举数字 0–3、场次归属、历史时间与金额保留。通过新增 Flyway 脚本发布，H2 单元 Schema 同步，空库、历史库和 V99 切换库均需验证。
- 新交易统一使用注入的 `Clock` 取 `Instant`，写 MySQL UTC 整秒。单次订单创建采一份时间。新截止为创建整秒加已验证的正整秒窗口，场次按出发时刻封顶。窗口改变仅作用于后创建订单。旧 `create_time`、`pay_time` 继续按兼容语义读取，外部对账以新流水的 UTC 时间为准。
- 首次发起支付在持有订单锁后取 UTC 时间，严格要求 `now < deadline`。真实异步成交用可信 `provider_paid_at_utc < deadline`。Webhook 接收时间只用于审计和处理延迟统计。网关时间未知时主动查询，不用接收时间代替。
- 新索引候选为 `(order_status,is_deleted,payment_deadline_at_utc,id)`。定时器分别使用新截止索引与历史查询，分配有界批次以免一侧饿死。最终事务仍带状态、关单证据及适用时间条件，扫描结果只作候选。
- 订单成交额继续用现有 `DECIMAL(10,2)`。新路线单在扣减取得路线锁后，以当前读保存路线价格和 CNY 币种。一律以服务端快照用 `BigDecimal` 精确转整数分，数据库交易额建议 `BIGINT` 分及 `CHAR(3)` 币种。对整数溢出、精度不符、金额或币种不匹配给出明确异常。

设计示意中，时钟只采样一次，日期转换不参与时间运算，保存完的截止不再依赖全局窗口。等于截止时 `isBefore` 返回 false。

```java
Instant createdAt = clock.instant().truncatedTo(ChronoUnit.SECONDS);
Instant deadline = createdAt.plus(configuredPaymentWindow);
if (sessionStartsAt != null && deadline.isAfter(sessionStartsAt)) {
    deadline = sessionStartsAt;
}
// create_time 仍使用兼容时区，新的交易截止按 UTC 保存。
LocalDateTime deadlineUtc = LocalDateTime.ofInstant(deadline, ZoneOffset.UTC);
boolean eligible = trustedProviderPaidAt.isBefore(deadline);
```

### 数据关系

```mermaid
erDiagram
    APPOINTMENT_ORDER ||--o{ PAYMENT_ATTEMPT : attempts
    APPOINTMENT_ORDER ||--o{ REFUND_ORDER : requests
    PAYMENT_ATTEMPT ||--o{ REFUND_ORDER : original_payment
    PAYMENT_ATTEMPT o|--o{ TRADE_OPERATION : drives
    REFUND_ORDER o|--o{ TRADE_OPERATION : drives
    PAYMENT_ATTEMPT o|--o{ TRADE_FACT_INBOX : matches
    REFUND_ORDER o|--o{ TRADE_FACT_INBOX : matches
    APPOINTMENT_ORDER o|--o{ TRADE_EXCEPTION : tracks
    APPOINTMENT_ORDER {
        bigint id PK
        bigint session_id
        decimal order_amount
        datetime payment_deadline_at_utc
        string payment_policy
        tinyint order_status
        string close_reason
        bigint applied_payment_id
    }
    PAYMENT_ATTEMPT {
        bigint id PK
        bigint order_id FK
        string merchant_payment_no UK
        string provider_payment_no
        string provider_account
        string channel
        bigint amount_minor
        string currency
        string status
        datetime provider_paid_at_utc
    }
    REFUND_ORDER {
        bigint id PK
        bigint order_id FK
        bigint payment_id FK
        string merchant_refund_no UK
        string provider_refund_no
        bigint amount_minor
        bigint requested_by
        string reason_code
        string status
        datetime provider_refunded_at_utc
    }
```

| 对象 | 约束与审计 |
| --- | --- |
| `payment_attempt` | 商户支付号全局唯一。渠道、商户号、非空第三方流水号组合唯一。订单和用户幂等键唯一，并保存规范化请求哈希。生成列仅对可继续或结果未知流水加每单一笔唯一约束。多笔被实际扣款的异常事实允许入账，订单最多应用一笔付款。 |
| `refund_order` | 记录原支付、订单、申请人、审核人、原因、币种、金额、渠道退款号和 UTC 时间。数据库约束退款与原付款属同一订单，商户退款号、非空第三方退款号和请求幂等键唯一。生成列防止同一原支付存在多个有效整单退款。金额在锁住原支付后只能等于原支付金额。已查明无退款才允许按批准流程重新执行，未知时沿用原商户退款号。 |
| `trade_operation` | 持久化创建、查询、关单、退款命令和关单意图。业务键与代次唯一，记录超时、下一轮时间、重试次数、租约、领取代次，以及创建命令是否可能已发往网关。订单取消原因为主动、超时或退款成功时写入订单。 |
| `trade_fact_inbox` | 收纳已验证 Webhook、同步响应和主动查询取得的外部事实。按渠道、商户、来源及来源内稳定事实标识去重。Webhook 使用事件 ID，查询使用渠道状态版本或规范化结果摘要。事实字段提交后不可覆写，处理状态单独记录。保存摘要、归属、重放所需的规范化字段、外部事件时刻与接收时刻。可接纳先到达的合法事件。 |
| `trade_exception` | 记录对账差异码、原状态、证据引用、状态、再查时间、处理人与结果，按外部流水及问题类型去重。已证实的异常扣款可作为持久订单资金冻结条件，即使原流水已不受活跃尝试唯一索引保护。管理员处置追加审计记录。 |

业务主键继续使用精确的 64 位 ID，API 序列化为字符串。外部号为网关不可变商户键，数据库为关联对建立索引与复合外键。关键写入均保存 UTC 创建和更新时间，精度约束和币种校验覆盖请求、适配器和数据库入账。

### 状态与转换权限

| 对象 | 拟议状态转换 | 发起者和持久化条件 |
| --- | --- | --- |
| 订单 | `WAIT_PAY → PAID`、`WAIT_PAY → CANCELLED`、`PAID → COMPLETED`、`PAID → CANCELLED` | 已验证的成功且按时付款才能置已付。确认不可再付款或异常退款已完成才能关闭待付。管理员才能完成已付订单，存续退款审核通过时冻结履约。已付退订只有渠道退款成功且可释放时关闭并记 `REFUND_CONFIRMED`。 |
| 支付尝试 | `CREATE_PENDING → OPEN / UNKNOWN / FAILED / CLOSED / SUCCEEDED`。 `OPEN / UNKNOWN` 可继续核实，最终走 `CLOSED / FAILED / SUCCEEDED`。 | 已授权用户创建本地流水。网关结果与签名事件只能经过服务端确认入账。已知已付不能被旧失败或关单事件覆盖。已为终态但后来发现确实扣款时记录新的核实事实并登记异常，订单保持既有终态。 |
| 退款申请 | `REQUESTED → REJECTED / APPROVED → SUBMITTED / UNKNOWN → SUCCEEDED / FAILED`。 `UNKNOWN` 可再次查询或按同号重试。 | 用户只能申请本人订单。管理员审核或可信异常策略批准。已验证退款才写成功，旧事件不能回退终态。完成前阻止重复有效退款。 |

```mermaid
stateDiagram-v2
    [*] --> WAIT_PAY
    WAIT_PAY --> PAID: 已核实按时交易
    WAIT_PAY --> CANCELLED: 无可再支付交易或异常退款已确认
    PAID --> COMPLETED: 管理员履约
    PAID --> CANCELLED: 已批准退款且资金退回
    CANCELLED --> [*]
    COMPLETED --> [*]
```

状态由数据库行锁、状态和版本条件更新及受影响行数共同约束。履约按钮、支付结果和退款进度分别从订单、支付流水和退款流水展示。异常导致用户需要等待时保留资金与订单的真实状态并显示处理中。

## B · 网关与 Webhook 边界

Java 适配器只接业务定义的不可变 DTO 和渠道配置。所有外部有副作用请求携带稳定、持久化的商户号，重试沿用同一个号。模拟网关作为独立本地进程，使用自己的交易存储、时钟、签名密钥和回调队列。支持超时前已扣款、对账延迟、重复送达和独立重启。模拟器没有 PetTravel 数据库账号，真实提供商适配器留待单独验收。

```java
public interface PaymentGateway {
    PaymentResult createPayment(CreatePayment command);
    PaymentResult queryPayment(String merchantPaymentNo);
    CloseResult closePayment(String merchantPaymentNo);
    RefundResult requestRefund(CreateRefund command);
    RefundResult queryRefund(String merchantRefundNo);
    VerifiedGatewayEvent verifyCallback(byte[] rawBody, CallbackHeaders headers);
}
```

- 先限制字节数、协议内容类型和速率，用受信配置按渠道和商户找验证器。对原始请求体验签，模拟协议用 HMAC-SHA256 与常量时间比较。接收时间、签名时间窗、外部交易时间分开，模拟器每次送达重新签名，事件 ID 固定。
- 服务端检查商户、外部号和本地商户号、订单归属、金额与币种。签名和配置不符直接拒绝。已验签但暂时对不上号或金额的消息进入有状态的异常收件箱，绝不把订单置已付。相同事件 ID 且同摘要是安全重试，摘要冲突保留审计并拒绝状态更新。
- 只有事件或既存同摘要收件记录可靠提交后返回协议成功 ACK。数据库不可用返回可重试结果。消息处理独立于 ACK，可用租约安全续跑。日志仅用脱敏事件编号、结果码、延迟和计数，完整签名、密钥、付款隐私与原始报文不进入日志。

## C · 关单、退款和最终一致性

```mermaid
sequenceDiagram
    participant U as 用户或定时关单
    participant A as PetTravel
    participant M as MySQL
    participant G as 独立支付网关
    participant R as Redis
    U->>A: 申请取消或订单超时
    A->>M: 锁订单并提交关单意图
    A->>G: 查单并请求关闭
    alt 明确无扣款且不能再支付
        G-->>A: 已关闭的可信状态
        A->>M: 按条件关单、回补对应库存、登记任务并提交
        A->>R: 提交后释放，失败由持久任务重试
    else 有可信扣款
        G-->>A: 商户号及实际扣款时间
        A->>M: 独立事务登记事实并核对支付资格
        alt 订单仍待付且按时
            A->>M: 应用支付，结束关单意图
        else 逾期、已关闭或额外付款
            A->>M: 记录异常及自动退款命令
            A->>G: 用稳定退款号请求整笔退款
        end
    else 结果未知
        A->>M: 记录重试与对账，保留占位
    end
```

```mermaid
sequenceDiagram
    participant G as 网关
    participant H as Webhook 入口
    participant M as MySQL
    participant W as 交易任务
    G->>H: 发送带签名事件
    H->>H: 验签与协议边界校验
    H->>M: 持久化或命中同摘要的事件
    M-->>H: 已提交
    H-->>G: 成功 ACK
    W->>M: 领取事件并按固定顺序锁业务记录
    W->>M: 条件更新流水、订单和补偿任务
    W->>G: 未知或冲突时，事务外对账
```

### 事务边界和幂等

1. **提交意图。** 锁订单后验证当前用户、订单状态、时间、金额及业务幂等键。创建本地支付尝试和外部命令，或者写关单意图。工作线程发送创建前在同一订单锁下校验意图和领取代次，并提交“可能已发送”标记。禁止关单后新增发送。网关须对商户支付号提供原子关闭终态，模拟网关允许先关闭尚未到达的创建号，并拒绝同号迟到创建。单次查询 `NOT_FOUND` 或网络超时无法证明不会发生未来扣款，保留 UNKNOWN。不能提供可信不可再扣款证明的适配器不执行自动库存释放。
2. **执行外部调用。** 使用短租约领取任务并提交，再执行网络调用。网络超时记录 UNKNOWN，优先按原商户号查单。工作线程在外部成功后宕机时由租约回收，使用同一商户号重试。验证过的同步响应及查询结果，与回调一样先在独立事务归档成不可覆盖的资金事实。领取代次只限制旧任务覆盖处理状态，晚到的可靠资金事实仍须入账。
3. **结算事实。** 订单状态 CAS 只应用当前流水和可信外部证据。已证实的例外扣款持久化成资金冻结，直至匹配到原商户退款流水的可信结果；期间拦截新支付和无资金关单。对已关闭或失败的支付尝试，只有新证据确证曾扣款时才能将资金流水修正为成功，原状态和事实证据由异常记录与收件表留存。先读不可变归属，场次库存释放路径按现有场次 → 订单取锁，路线级保持原订单 → 路线写入顺序。只处理交易的路径只取订单、支付、退款记录，不回头申请场次锁。履约、取消与审核在同一订单上串行，租约完成用领取代次 CAS。
4. **释放库存。** 只在订单成功转为取消且本次确需释放时，按历史路线或实际场次更新 MySQL 并提交唯一库存释放任务。Redis 仍走现有提交后恢复与对账。取消订单的迟到退款仅更新资金流水，已释放库存不再写。
5. **对账。** 有界扫描 UNKNOWN、待关单、待确认退款、异常与积压未消费事件。按原商户号主动查单，摄入与 Webhook 相同的统一结算逻辑。若退款资金已到账但库存回补 SQL 失败，回滚本地业务更新，保留已确认的外部事实与差异，继续结单或转人工，绝不再用新退款号发起。超过重试预算转人工，并提供人工再查与重排入口。没有可确定事实时不开放直接改成支付或退款成功的管理接口。

现有 `inventory_compensation_task` 主要负责提交后的 Redis 操作。支付和退款需在进行外部操作前提交命令，还需保存确认状态、商户幂等和请求代次，建议新增窄用途 MySQL 命令表与收件表。继续采用模块化单体及已有调度机制，MVP 无需引入消息中间件。

## D · 拟议 API 与页面

| 接口 | 用途与权限 |
| --- | --- |
| `GET /api/order/mine` | 兼容追加截止时间、交易能力与交易状态摘要。历史未知字段为空。 |
| `POST /api/orders/{orderId}/payments` | JWT 本人，输入允许的渠道，使用 `Idempotency-Key`。网关模式下服务端价格为准，返回待付或处理中及模拟收银动作，以状态查询确认结果。 |
| `GET /api/orders/{orderId}/payments/{paymentNo}` | JWT 本人。展示本地可信状态，未知时按频率限制安排主动查询。 |
| `POST /api/orders/{orderId}/refunds`、`GET /api/orders/{orderId}/refunds` | JWT 本人，发起整单退款并查询进度。申请只允许业务原因字段，金额由原支付决定。 |
| `POST /api/payments/webhooks/{channel}` | 渠道签名鉴权，独立限流，只有实际回调路径从用户 JWT 拦截中放行。 |
| `GET /api/admin/payments`、`GET /api/admin/refunds`、`GET /api/admin/trade-exceptions` | 使用现有动态管理员校验，分页、按状态及时间筛选，隐去不必要敏感字段。 |
| `POST /api/admin/refunds/{refundNo}/review`、`POST /api/admin/trade-operations/{operationId}/retry` | 管理员审核退款与调度安全重试，记录当前管理员、理由、对象和结果。 |

网关模式启用前可用 DEMO 保持现有环境验证。全局开关只控制是否接受新支付和采用哪种新订单策略。已绑定 GATEWAY 的订单始终由交易链路处理收件、查单、关单和退款，暂停新交易时也继续核对已发生资金。旧演示入口按订单策略拒绝网关单，遇到未知策略停止自动动作。切换前停用旧二进制写入及定时作业。出现网关流水后，回退只能使用理解交易政策和资金收件箱的制品。前端以服务端账本状态刷新，倒计时仅提示，超时、待查和失败使用不同操作入口。只有可信退款成功才渲染退款成功。

## E · TDD 验收和顺序

| 阶段 | RED 与独立验收 |
| --- | --- |
| A | 新旧订单同库，已有历史截止和金额均未被猜测回填。配置变更不影响旧新订单的固定截止。测试锁等待跨截止、等于截止、两种预约和空库、历史、已切换 Flyway 路径。保持历史接口字段和状态兼容。 |
| B | 模拟器独立状态，验证正确及伪造回调、商户、业务归属、金额、币种、重复和冲突事件、乱序、故障和可靠 ACK。实际付款只用本地模拟。 |
| C | 真实 MySQL/Redis 验证并发支付、支付对主动取消及自动停止、晚到账、网关已执行但本地失败、租约失效后创建请求晚到、重复或超额退款、退款超时、已确认退款后本地库存事务回滚、退款失败或未知时的履约冻结、Redis 故障及重试。故障注入覆盖持久化前后和外部调用前后，断言订单状态、每个渠道流水以及各库存键。 |
| D | 验证 JWT 越权、管理员权限和审计、金额篡改、截点显示与未知查询。桌面浏览器完成模拟支付与退款全流程，核对前端不自判成功。 |
| E | Java 17 全量与 Surefire 用例对照保留现有 306 项。四套原容器用例零跳过。新测试在每阶段先 RED 后 GREEN，再自审、测试、本地提交。 |

核心 Java 知识点包括 `Instant` 与 `LocalDateTime` 的存储语义、 `BigDecimal` 精确转换、状态机与 CAS、Spring 代理事务、InnoDB 锁序、幂等键与重放窗口、Webhook ACK 和收件箱、租约代次、最终一致性。评审时可追问：为什么支付发起和支付实际发生用不同时间。为什么超时不能当作失败。为什么 Redis 恢复在提交之后。为什么确认退款后也有无需释放库存的路径。

本阶段等待 D1–D5 确认。后续先将 A 的模型和新增 Flyway 落地，再按 B–E 连续实施。模拟网关只提供设计边界，真实资金及生产切换属于后续独立验收。
