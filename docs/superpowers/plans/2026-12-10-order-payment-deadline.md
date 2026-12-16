# PET-007 支付截止与自动关单计划

**目标** 订单在截止时及之后无法首次付款。支付与取消只发生合法状态迁移，重复请求和事务失败保持库存一致。

**现有链路** 支付通过 `AppointmentOrderController#pay → AppointmentOrderServiceImpl#pay → AppointmentOrderMapper#markPaid` 更新待付状态，SQL 漏了截止谓词。自动关单按 JVM 时间减配置窗口筛候选，再走 `OrderCancellationService → OrderCancellationTransactionService`。主动取消复用取消事务，带本人约束。MySQL 状态、库存回补和任务同事务，Redis 释放失败由已有任务重试。状态为待付、已付、取消、完成，现有 DB 以 `create_time` 存创建时间。

**实现边界** 保留默认 15 分钟和既有 `DATETIME`。统一使用可注入的 JVM 时钟，生产沿用既有 JVM 时区，部署实例须一致。应用在取得订单行锁后取时，将截止比较作为 SQL 条件执行。自动关单写入同样复核创建时间。取消只有外层事务真实提交后才释放 Redis。保留业务状态码、Redis Lua、补偿协议及 Flyway 历史。

- [x] 在真实 MySQL/Redis 测试中复现截止时付款错误和重复付款响应错误。
- [x] 实现行锁后取时、SQL 时间谓词和本人重复付款幂等。
- [x] 实现超时关单分支及外层事务提交后的库存释放。
- [x] 覆盖付款、主动取消、定时关单和重放竞态，验证 SQL、Redis 与补偿记录。
- [x] 用 Java 17 全量回归、真实 HTTP 冒烟和报告门禁验收并记录结果。

最终验收记录见 [PET-007 技术报告](../../pet-007-order-payment-deadline.md)。
