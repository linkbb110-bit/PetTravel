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
