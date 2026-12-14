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
