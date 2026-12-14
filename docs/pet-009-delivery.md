# PET-009 交易工程交付记录

分支 `codex/pet-009-payments`。设计基线 `35a9a48`，D1–D5 已确认。切换前的独立演练见 [场次模式报告](pet-009-cutover-rehearsal.md)，业务方案见 [交易领域设计](pet-009a-trade-design.md)。

## A · 支付截止和交易数据

[OrderPaymentWindow](../src/main/java/com/nfu/pettravel/service/OrderPaymentWindow.java) 从同一 `Clock` 样本计算旧兼容展示时间和 UTC 截止。新订单按整秒保存，场次截止为创建时间加窗口与出发时间中的较早值。等于截止时，首次付款的条件更新拒绝。全局窗口只影响后创建的新订单。

[BookingTransactionServiceImpl](../src/main/java/com/nfu/pettravel/service/impl/BookingTransactionServiceImpl.java) 在路线库存更新持有行锁后，以当前读生成成交快照。[SessionBookingTransactionService](../src/main/java/com/nfu/pettravel/service/SessionBookingTransactionService.java) 用同一次 UTC 采样判定场次可售及固定截止。预扣、确认任务和库存恢复保持已有库存归属。

[AppointmentOrderServiceImpl](../src/main/java/com/nfu/pettravel/service/impl/AppointmentOrderServiceImpl.java) 在持有本人订单锁后采样时钟。演示模式按固定截止或历史兼容分支执行 CAS。网关模式关闭旧演示端点。历史空截止按已知配置处理，不回填，也不显示推算值。

[OrderTimeoutTask](../src/main/java/com/nfu/pettravel/task/OrderTimeoutTask.java) 分批扫描固定截止和历史创建时间。付款与取消仍使用各自合法条件更新。网关归属的订单由交易关单路径处理，旧扫描或直接取消不能绕过这一边界。

`pettravel.trade.mode` 默认 `DEMO`。明确切到 GATEWAY 后，配置 `pettravel.order.legacy-payment-timeout` 和 `pettravel.order.legacy-payment-zone` 才会按已核实的历史策略自动关单。历史订单仍可查询及主动取消。零元订单写 `FREE` 策略，后续由独立确认与取消处理。

Flyway `V20261213.01–.03` 追加固定截止、不可变交易策略、账本、收件证据和耐久任务表。历史字段不补齐。已切换的库走普通向前迁移。仍在 LEGACY 且先应用了交易迁移的库，后续受控切换需同时加载两个 Flyway 位置，并在执行 V99 的步骤临时设 `spring.flyway.out-of-order=true`。V99 成功后恢复关闭该选项并保留两处位置。无临时开启该选项时，旧版本脚本保持未落地，SESSION 启动门禁继续保护。

RED 记录 `pet009a-red.log`。真实场次预约后读取新增列，旧基线返回 `Unknown column 'payment_deadline_at_utc'`。

Java 17 全量 `mvnw.cmd -o -B -ntp clean verify` 通过 317 项，失败、错误及跳过均为 0。四套真实容器验收为迁移 10、旧库存 4、支付与关单 26、场次 39。日志为 `pet009a-full.log`。A 是本地增量提交，网关执行与零元确认分别由 B 与 C 接通。

实际应用在一次性 MySQL/Redis 上从 15 分钟窗口切到 1 秒并重启。第一笔订单的固定截止未变且可按时付款，重启后新下单按 1 秒真实过期。切到网关模式后，历史空截止和金额在 API 保持为空，演示付费拒绝，历史取消恢复了 MySQL 及 Redis 路线库存。详见 `pet009a-restart.log`。

## B · 模拟网关、证据收件与关单

- `POST /api/orders/{orderId}/payments` 使用 JWT 和 `Idempotency-Key`。金额以服务端快照转换成分，网关请求从订单和本地商户流水生成。 `GET /api/orders/{orderId}/payments/{merchantPaymentNo}` 限订单所有者读取支付状态。
- 独立进程 `scripts/payment-simulator.cjs` 监听 127.0.0.1，使用自己的状态文件。关闭与付款互斥，先关单时也保留该商户号的关闭终态。模拟器的出站回调可注入重试、重复、延迟或丢响应故障。应用 Java 适配器采用固定回环地址、拒绝重定向、限制请求耗时与响应体。
- `POST /api/payments/webhooks/simulator` 以模拟渠道的 HMAC、UTC 时间窗口和原始字节鉴权。只有独立的收件事务提交后才返回 `SUCCESS`。同标识异文进入人工复核。签名有效但协议不兼容的事件带摘要持久化。模拟报文隐私数据或密钥不会写入应用日志。
- 订单锁内记录支付和关单意图。工作线程在短事务领取并提交代次与发送状态，在事务外请求模拟网关，先提交结果证据再应用。丢失响应或 `NOT_FOUND` 不能作为终态证据。确认付款按渠道扣款 UTC 时刻判断，迟于或等于截止写入异常。支付状态变更和库存释放接受各自的严格条件更新。
- 关单最终使用 `OrderCancellationTransactionService` 核对耐久关闭证据、未完成尝试和冲突事实。MySQL 订单状态、库存与释放任务同事务，Redis 仍只在提交后按订单原归属更新。

模拟网关配置使用 `pettravel.trade.mode=GATEWAY`、`pettravel.trade.simulator-url=http://127.0.0.1:<port>` 和 `pettravel.trade.provider-account`。密钥只从 `PETTRAVEL_TRADE_SIMULATOR_KEY`、`PETTRAVEL_TRADE_WEBHOOK_SECRET` 获取。模拟器还需要端口、回调地址和独立状态文件的环境变量 `PETTRAVEL_TRADE_SIMULATOR_PORT`、`PETTRAVEL_TRADE_CALLBACK_URL`、`PETTRAVEL_TRADE_SIMULATOR_STATE`。状态文件应由单一进程独占。

RED 记录 `pet009b-red-final.log`，已认证请求预期业务拒绝 409，旧基线却缺少处理器并返回 500。独立模拟器证据 `pet009b-simulator-smoke.log` 包括关闭墓碑阻断迟到请求、回调 503 后同事件重试、丢失创建响应后查单稳定、重复退款保护及独立进程重启。

真实容器追加复现 `pet009b-conflict-red.log`。两笔不同金额订单遇到相同的已验签事件标识时，原实现只保留了第一笔。修复后原事实与异文分别保存，每份关联人工复核记录。相同异文重发仍只保存一份。关单证据与本地库存释放分别续跑，释放受阻会退避并在八次后登记人工复核，待处理批次可以继续前进。

复现与验证路径见 [真实 MySQL/Redis 支付测试](../src/test/java/com/nfu/pettravel/service/GatewayPaymentMysqlRedisIntegrationTest.java)、[Java 模拟渠道协议测试](../src/test/java/com/nfu/pettravel/payment/gateway/SimulatorPaymentGatewayTest.java) 和 [模拟网关](../scripts/payment-simulator.cjs)。异步工作线程只将确切的已关闭状态作为模拟渠道的不再扣款证明。协议不支持的付款终态保留审核证据。

Java 17 全量 `mvnw.cmd -o -B -ntp clean verify` 通过 334 项，失败、错误及跳过均为 0。按 Surefire XML 的类名和用例名核对，PET-008 原 306 项和 A 的 317 项完整保留。实际容器运行 92 项，包括真实 MySQL 迁移 10 项、旧库存 4 项、支付截止和取消 26 项、场次 40 项、网关支付 12 项。支付适配器另有 4 项独立签名与协议测试。日志为 `pet009b-hardened-full.log`。

本地 Spring Boot、独立 Node 模拟器、MySQL 8.4、Redis 7.4 和实际 HTTP 的联合验证通过。创建应答丢失后按原商户号恢复，模拟付款后订单最终已付，重复签名投递没有重复入账，库存仍正确占用。证据为 `pet009b-hardened-protocol-run.log`。

## C · 整单退款、人工复核与零元确认

退款申请限本人订单，审核和解冻限数据库当前角色为管理员的账号。整单金额来自已应用的原支付流水。普通退款需要可信的未来出发时间，缺少该时间的路线单保留记录供查询。零元订单由独立入口确认，账本 `channel=FREE` 不填第三方字段。存在可信未来出发时间的已确认零元场次单可主动退订。 [退款和零元接口](../src/main/java/com/nfu/pettravel/payment/TradeRefundController.java)

审核和核销先锁定同一订单。审核事务写入 `APPROVED`、任务和操作审计。在外部调用前提交发送标记，随后按原商户退款号查单。超时和查无结果保持冻结。查询仍找不到时只允许同号幂等重试。超过重试预算或到达出发时刻进入人工复核，待查或已知冲突期间继续冻结。 [退款服务](../src/main/java/com/nfu/pettravel/payment/RefundService.java) · [退款作业](../src/main/java/com/nfu/pettravel/payment/RefundWorker.java)

验签和同步查询返回走同一收件箱。状态写入按原支付号、商户、订单、币种、分值和时间核对。可信退款与 MySQL 订单、对应库存及耐久释放任务同事务提交，Redis 提交后恢复。若本地事务失败，已归档的外部事实独立保留，可重放同一事务。停售、截止和活动结束不因恢复库存而改变可约性。 [退款事实处理](../src/main/java/com/nfu/pettravel/payment/RefundLedger.java) · [库存交易](../src/main/java/com/nfu/pettravel/service/impl/OrderCancellationTransactionService.java)

超期、已关闭及额外扣款按原流水申请整笔异常退款。已关闭订单保持关闭。已付有效订单收到额外款项时，退款仅退额外扣款。旧尝试有可信扣款而新尝试仍可扣款时，先请求关闭新尝试，待旧款退回且新尝试确认关闭才释放名额。复用原订单的路线或场次库存归属。 [支付事实处理和关单决策](../src/main/java/com/nfu/pettravel/payment/PaymentLedger.java) · [关单与履约 SQL](../src/main/resources/mapper/AppointmentOrderMapper.xml)

渠道确认未退款时，审核资格、有效状态及出发时间仍需二次核对才能解冻，追加一条管理员审计。渠道报告原流水已按其他退款号退回属于证据冲突。模拟器 v2 将此前对重复退款号的 `FAILED` 迁移为 `ALREADY_REFUNDED`，并以专用 REJECT 故障模拟可证明无资金影响的拒绝。MySQL 新增迁移 `V20261213.04`，为旧退款默认保留空解冻时间，并引入追加式操作审计。 [本地模拟渠道](../scripts/payment-simulator.cjs) · [审计迁移](../src/main/resources/db/migration/V20261213.04__add_refund_release_audit.sql)

```mermaid
stateDiagram-v2
    [*] --> REQUESTED: 用户提交
    REQUESTED --> REJECTED: 拒绝申请
    REQUESTED --> APPROVED: 审核加锁并冻结
    APPROVED --> SUBMITTED: 持久记录发送
    SUBMITTED --> UNKNOWN: 响应不确定
    SUBMITTED --> SUCCEEDED: 可信资金事实
    UNKNOWN --> SUCCEEDED: 同号查询或回调
    SUBMITTED --> FAILED: 证明未退款
    UNKNOWN --> FAILED: 证明未退款
    FAILED --> FAILED: 审计解冻履约
```

RED 记录 `pet009c-red.log`、`pet009c-capture-red.log` 和 `pet009c-departure-red.log`，分别覆盖缺失本人退款和零元确认入口、旧流水扣款时新流水仍可支付，以及未知退款到达出发时间时缺少复核记录。独立模拟器回环证据 `pet009c-simulator-smoke.log` 覆盖不可反转的拒绝、丢失退款应答、同号查询、重复退款上限、带签名回调及重启兼容。

首轮全量的真实容器用例全部通过。共享 H2 测试库多次初始化时，新审计表未清理，造成后续 Spring 测试上下文加载失败。修复延续测试 Schema 的初始化方式，补上审计表清理，现有测试断言和 MySQL 正式迁移未因此调整。

最终 Java 17 全量 `mvnw.cmd -o -B -ntp clean verify` 通过 349 项，失败、错误及跳过为 0。按用例名对照保留 PET-008 原 306 项和 B 阶段 334 项。真实容器执行 107 项，包括迁移 11 项、旧库存 4 项、支付截止和取消 26 项、场次 40 项和网关交易 26 项。新迁移测试验证从 B 升级保留已存在支付和退款账本。证据为 `pet009c-final-full.log` 及 Surefire XML。

实际 Spring Boot、模拟网关、MySQL、Redis 与 HTTP 联调通过。场次付费退款在渠道丢弃应答后仍结算，订单关闭且只登记一次对应场次库存释放。渠道确认拒绝退款后保持冻结，管理员按可信事实解冻后才能核销，并留下审计记录。历史路线库存没有受到场次退款影响。证据为 `pet009c-protocol-smoke.log`。

## D · 用户交易与运营管理

「我的订单」显示服务端固定支付截止，按北京时间呈现。用户在支付详情中发起模拟支付或查询已存在的流水。客户端保留未确认请求的幂等键，合法重试提示来自 GET 结果。打开模拟收银台只接受回环地址与对应流水的 checkout 链接。付款与退款结论来自服务端账本，刷新详情及关闭对话框可同步订单状态。网关模式下历史待付订单只显示允许的操作，零元订单单独确认。 [用户交易界面](../src/main/resources/static/travel/trade.js)

「交易管理」使用数据库当前角色决定入口权限。运营端可查看分页支付流水、退款流水、异常和失败任务，查询按订单、状态和游标过滤。敏感请求摘要、签名和密钥不进入运营 DTO。审核、解冻及重试追加操作审计。 [运营控制器](../src/main/java/com/nfu/pettravel/payment/TradeAdminController.java) · [运营页面](../src/main/resources/static/travel/trade-admin.js)

| 接口 | 可见范围与语义 |
| --- | --- |
| `GET /api/orders/capabilities` | 本次认证的用户。返回演示模式、当前交易管理员能力。 |
| `GET /api/orders/{orderId}/payments` | 订单本人。最多 20 笔，从最新开始。只有最新终态可能提示允许发起下一笔。 |
| `GET /api/admin/payments`、`refunds`、`trade-exceptions`、`trade-operations` | 当前管理员。游标分页，支持 `orderId` 与 `status`。 |
| `POST /api/admin/trade-operations/{operationId}/retry` | 当前管理员。CAS 重新排程同一命令，保留可能已发出标记及原商户号。已确认的关闭只重新排程本地释放。 |
| `POST /api/admin/trade-facts/{factId}/retry` | 当前管理员。仅允许重放已持久化且因技术故障耗尽重试次数的事实。工作线程在事务中重新核对原始证据并结算。 |

RED 记录 `pet009d-red.log` 与 `pet009d-fact-red.log`，覆盖本人支付查询、运营权限和重放已归档退款事实。重放用例通过真实 MySQL、Redis 人为触发本地库存事务失败，再恢复同一已验证事实并确认网关退款请求仅发送一次。

D 专项通过 58 项，失败、错误及跳过为 0。包括 29 项真实 MySQL/Redis 网关交易用例、24 项 JWT 动态鉴权用例、4 项模拟协议用例及 1 项订单控制器测试。浏览器使用独立 Chrome 会话和隔离容器，走通登录、选场次预约、模拟收银、申请退款、运营审核与实际进度。MySQL 和 Redis 同步恢复一个场次名额，旧路线库存不变。内置浏览器桥接不可用，实际浏览器验收使用已安装的 Chrome 和本地 Playwright。证据为 `pet009d-focus.log`、`pet009d-browser.log` 及桌面和移动截图。

## E · 架构、运维与交付验收

### ER 图

```mermaid
erDiagram
    CAMP_ROUTE ||--o{ ROUTE_SESSION : defines
    CAMP_ROUTE ||--o{ APPOINTMENT_ORDER : books
    ROUTE_SESSION o|--o{ APPOINTMENT_ORDER : allocates
    APPOINTMENT_ORDER ||--o{ PAYMENT_ATTEMPT : records
    PAYMENT_ATTEMPT ||--o{ REFUND_ORDER : reimburses
    APPOINTMENT_ORDER ||--o{ TRADE_OPERATION : schedules
    PAYMENT_ATTEMPT o|--o{ TRADE_OPERATION : targets
    REFUND_ORDER o|--o{ TRADE_OPERATION : targets
    TRADE_FACT_INBOX o|--o{ TRADE_EXCEPTION : documents
    APPOINTMENT_ORDER o|--o{ TRADE_EXCEPTION : tracks
    APPOINTMENT_ORDER ||--o{ INVENTORY_COMPENSATION_TASK : recovers
    APPOINTMENT_ORDER ||--o{ TRADE_ACTION_AUDIT : audits

    APPOINTMENT_ORDER {
        bigint id PK
        bigint route_id
        bigint session_id
        decimal order_amount
        datetime payment_deadline_at_utc
        bigint applied_payment_id
        string payment_policy
    }
    PAYMENT_ATTEMPT {
        bigint id PK
        bigint order_id FK
        string merchant_payment_no UK
        bigint amount_minor
        datetime provider_paid_at_utc
        string status
    }
    REFUND_ORDER {
        bigint id PK
        bigint order_id FK
        bigint payment_id FK
        string merchant_refund_no UK
        bigint amount_minor
        string purpose
        string status
        datetime unfrozen_at_utc
    }
    TRADE_OPERATION {
        bigint id PK
        string operation_key
        bigint claim_version
        boolean may_have_been_sent
        datetime next_attempt_at_utc
    }
    TRADE_FACT_INBOX {
        bigint id PK
        string source
        string fact_key
        string digest
        string event_status
        datetime occurred_at_utc
    }
```

场次为空的订单沿用路线库存。订单的 `applied_payment_id` 通过复合外键绑定本订单的付款。收件箱按渠道与来源内部事件标识去重，允许先于本地业务匹配提交。审计和库存任务与订单为业务关联，可按订单查历史。 [交易流水 DDL](../src/main/resources/db/migration/V20261213.02__create_payment_and_refund_ledger.sql) · [交易任务与事实 DDL](../src/main/resources/db/migration/V20261213.03__create_trade_inbox_and_operations.sql)

### 订单与支付转换

```mermaid
stateDiagram-v2
    state OrderLifecycle {
        [*] --> WAIT_PAY
        WAIT_PAY --> PAID: 截止前可信付款或零元确认
        WAIT_PAY --> CANCELLED: 无继续扣款可能或异常退款完成
        PAID --> COMPLETED: 管理员核销且履约未冻结
        PAID --> CANCELLED: 原款退回或零元退订
    }
    state PaymentLifecycle {
        [*] --> CREATE_PENDING
        CREATE_PENDING --> OPEN: 渠道开启收银
        CREATE_PENDING --> UNKNOWN: 传输结果不确定
        CREATE_PENDING --> SUCCEEDED: 可信付款先到
        CREATE_PENDING --> CLOSED: 渠道确认关闭且无扣款
        OPEN --> SUCCEEDED: 可信付款
        OPEN --> UNKNOWN: 关闭结果不确定
        UNKNOWN --> OPEN: 查单确认仍开放
        UNKNOWN --> SUCCEEDED: 同号查单或可信回调
        OPEN --> CLOSED: 渠道确认关闭
        UNKNOWN --> CLOSED: 渠道确认关闭
        CLOSED --> SUCCEEDED: 新证据确认实际扣款并进入异常退款
    }
```

FREE 账本直接进入成功，第三方字段保持为空。支付流水的迟到成功转入异常退款时，已关单的订单状态保持关闭。退款状态图见 C。

### 交易时序

```mermaid
sequenceDiagram
    participant U as 用户或运营
    participant A as PetTravel API
    participant M as MySQL
    participant W as 交易工作线程
    participant G as 独立模拟网关
    participant R as Redis

    U->>A: 发起支付或审核退款
    A->>M: 锁订单并提交原商户号与命令
    W->>M: 领取租约并持久化发送标记
    W->>G: 事务外调用
    alt 应答丢失
        G-->>W: 结果不确定
        W->>G: 按原商户号查询结果
    end
    G->>A: 发送签名回调
    A->>A: 校验原始报文、时间窗和签名
    A->>M: 独立提交原事实和摘要
    A-->>G: SUCCESS
    W->>M: 按场次、订单、事实顺序校验并结算
    opt 应释放对应库存
        W->>M: 同一事务完成订单、库存和耐久释放任务
        W->>R: 提交后恢复 Redis
    end
    U->>A: 刷新支付或退款状态
    A-->>U: 返回当前服务端账本
```

### Java 调用链

1. `OrderPaymentWindow.bookingTime` 从一次 `Clock` 采样计算固定 UTC 截止。不允许首次付款的边界为 `now >= deadline`。渠道扣款时刻单独存储。 [时间规则](../src/main/java/com/nfu/pettravel/service/OrderPaymentWindow.java)
2. `PaymentService.begin` 先锁本人订单，查询幂等键，再核对状态和金额。事务内创建一笔流水和一项命令。更新失败时数据库回滚，外部还没有收到命令。 [支付服务](../src/main/java/com/nfu/pettravel/payment/PaymentService.java)
3. `PaymentWorker` 先领取加代次的租约，后执行独立 HTTP。超时发起同号查单。Webhook 与命令结果都归档到 `TradeFactIngress.persist`，这个事务独立提交。 [工作线程](../src/main/java/com/nfu/pettravel/payment/PaymentWorker.java) · [收件箱](../src/main/java/com/nfu/pettravel/payment/TradeFactIngress.java)
4. `RefundService.review` 与 `AppointmentOrderServiceImpl.complete` 共用订单行锁。审核先赢时写入冻结，核销先赢时不能再批准退款。 `RefundWorker` 对未知应答保留原退款号。 [退款审核](../src/main/java/com/nfu/pettravel/payment/RefundService.java) · [核销入口](../src/main/java/com/nfu/pettravel/service/impl/AppointmentOrderServiceImpl.java)
5. `RefundLedger.apply` 核对可信退款的金额、原支付号和关联订单。结算成功后，同一 MySQL 事务写入状态、原归属库存与释放任务。 `OrderCancellationService` 提交后恢复 Redis，失败时由既有恢复任务续跑。 [结算代码](../src/main/java/com/nfu/pettravel/payment/RefundLedger.java) · [提交后释放](../src/main/java/com/nfu/pettravel/service/OrderCancellationService.java)

### 本地启动与验收范围

使用 JDK 17、Docker Desktop 和本地 Node.js。日常入口和隔离交易环境见 [本地交易演示](pet-009-local.md)。CI 门禁读取 Surefire XML，对真实迁移和库存、交易测试设定最低执行数，并拒绝失败、错误或跳过。 [测试门禁](../scripts/verify-surefire.py) · [CI 配置](../.github/workflows/backend-ci.yml)

### 修改文件分组

| 范围 | 主要文件 |
| --- | --- |
| 时间与数据 | `OrderPaymentWindow.java`、`AppointmentOrder.java`、`AppointmentOrderMapper.xml`、`V20261213.01–.04` 四份迁移 |
| 网关与交易记录 | `PaymentGateway.java`、`SimulatorPaymentGateway.java`、`payment-simulator.cjs`、`PaymentService.java`、`PaymentWorker.java`、`TradeJobQueue.java`、`TradeFactIngress.java` |
| 退款及库存联动 | `RefundService.java`、`RefundWorker.java`、`RefundLedger.java`、`FreePaymentService.java`、`OrderCancellationService.java`、`OrderCancellationTransactionService.java`、`AppointmentOrderServiceImpl.java` |
| API 和网页 | `TradePaymentController.java`、`TradeRefundController.java`、`TradeAdminController.java`、`TradeAdminService.java`、`TradeAudit.java`、`travel/app.js`、`trade.js`、`trade-admin.js` |
| 测试与工程 | `GatewayPaymentMysqlRedisIntegrationTest.java`、`RouteSessionMysqlMigrationTest.java`、`SimulatorPaymentGatewayTest.java`、`verify-surefire.py`、本报告与本地演示指南 |

从设计基线 `35a9a48` 核对本地全部变更可运行 `git diff --name-status 35a9a48..HEAD`。

### 最终运行证据

| 验证 | 结果 | 证据 |
| --- | --- | --- |
| Java 17 `mvnw.cmd -o -B -ntp clean test` | 352 项通过，0 失败、0 错误、0 跳过 | `pet009e-full.log`、`pet009e-surefire` |
| 历史用例逐项对照 | PET-008 的 306 项和 C 的 349 项按类名及用例名保留 | `pet009e-original-evidence.txt`、`pet009e-c-evidence.txt` |
| 容器门禁 | 110 项实际执行，包括 99 项 MySQL/Redis 集成和 11 项 MySQL 迁移。旧库存 4、支付截止和关单 26、场次 40、交易 29 | `pet009e-container-gate.txt` |
| 用户及运营浏览器 | Chrome 完成登录、场次预约、模拟付款、退款申请、审核和结果查询。桌面及 390 像素移动视口采证 | `pet009d-browser.log`、`pet009-user-refund.png`、`pet009-admin-refund.png`、`pet009-user-mobile.png` |
| JVM 强制退出与恢复 | 渠道退款已成功，本地未收到成功事实且未释放库存时终止隔离 JVM。重启后同一原退款流水结算成功，MySQL 和 Redis 仅恢复一个场次名额，旧路线库存不变 | `pet009e-crash.log` |

浏览器和 JVM 实验使用 D 打包的应用，SHA-256 为 `2dc8ec22fe20e02d347f9f6184c9d6b66faa9dfad82784a0ce867fd7d3334a42`。E 的改动集中在验证门禁与文档，最终全量测试从 E 的工作树运行。

### 遗留风险

- 已接入进程独立的本地模拟网关。真实渠道的签名、关单、退款、证据查询及支付时间精度需要按各自协议验收。
- 模拟器的 JSON 账本由单一进程持有。已有网关流水时要保全渠道配置、状态文件和已写入的交易表。生产切换涉及写入版本隔离和备份。
- 已确认扣款与退款证据发生冲突时，保留人工复核与冻结状态。运营入口可以重新核对符合条件的既有任务，人工资金认定仍需可信渠道材料。
- 缺少可信出发时间的旧路线单继续显示历史记录。普通预出发退款和已确认零元退订需要明确的时间证据。
- MySQL 8.4 隔离迁移通过。当前 Flyway 在日志中提示 MySQL 8.4 超出其声明验证范围，生产环境仍需预检与升级演练。

### 本地提交

| 阶段 | 提交 |
| --- | --- |
| 场次模式隔离演练 | `7a11b95` |
| 技术设计及 D1–D5 | `35a9a48` |
| A · 固定截止、交易领域迁移 | `315dec5` |
| B · 模拟网关、Webhook 与查单 | `9e5dfdb` |
| C · 退款、补偿、零元确认 | `5982398` |
| D · 用户端与运营工作流 | `5792f1e` |

### 专项复习题

1. 固定截止应存 `Instant` 对应的 UTC 时刻还是本地显示时间，为什么。
2. 等于截止时首次付款应失败。MySQL 的条件更新要怎样表达这条边界。
3. 为什么支付发起、实际扣款和 Webhook 接收是三个时刻。
4. 为什么关闭支付交易需要确凿的渠道证据，单次查单返回 `NOT_FOUND` 有什么含义。
5. 为什么应先提交支付命令再调用网关，同一商户流水号如何帮助宕机恢复。
6. 为什么要在收件箱事务独立提交后才返回 ACK，重复事件和同标识异文怎样分别处理。
7. 为什么退款审核与核销都要竞争同一个订单锁，哪一个赢会分别发生什么。
8. 场次锁、订单锁和事实锁依次获取如何防止库存恢复路径与预约死锁。
9. 为什么 Redis 恢复只能在 MySQL 提交后执行，失败时由哪张表接管。
10. 为什么未知、失败、已退款要分别建模，管理员重试为什么只重排既有命令与可信事实。
