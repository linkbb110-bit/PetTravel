# PET-007 订单支付截止与自动关单

开发基线 `3704f0ef22cf36229e2073a8b9325c586a45a37b`，本地分支 `codex/pet-007-order-payment-deadline`。本次处理演示支付、主动取消和自动关单的边界。生产表和历史 Flyway 迁移沿用现有版本。

## 1. 根因与修复前后的调用链

| 路径 | 修复前 | 修复后 |
| --- | --- | --- |
| 支付 | `AppointmentOrderController#pay` → `AppointmentOrderServiceImpl#pay` → `AppointmentOrderMapper#markPaid`。SQL 只要求本人、待付、未删除。即使已到期，只要定时任务尚未取消也会付款成功 | 在 MySQL 事务中锁定本人未删除订单。已付或已核销的重试直接确认；首次付款在获得锁后取时，用同一 SQL 校验本人、状态、软删除和创建时间上界 |
| 自动关单 | `OrderTimeoutTask#cancelTimeoutOrders` 默认以 JVM 时间减 15 分钟筛候选，再透过 `cancel(orderId, null)` 进入通用取消。写入只校验待付状态 | 共享时钟和窗口筛出候选。 `OrderCancellationService#closeExpired` → `OrderCancellationTransactionService#closeExpiredWaitPay`。写入时再用相同 cutoff 复核到期及待付 |
| 主动取消 | `AppointmentOrderController#cancel` → `OrderCancellationService#cancel` → `OrderCancellationTransactionService#cancelWaitPay`。状态、MySQL 加回及任务同事务；方法返回后立即释放 Redis | 本人取消的 CAS 条件与响应沿用原合同。如果方法加入外层事务，Redis 路径等待真正提交，并核对释放任务确实提交后才执行 |
| 补偿与对账 | Redis 释放失败保留 `ORDER_RELEASE`，恢复任务负责重试，按路线定期核对 MySQL 与 Redis | 沿用现有任务和 Lua 幂等标记。外层 `afterCommit` 回调以独立事务读取释放凭据及提交完成状态 |

**确认的缺陷。** 基线 `src/main/resources/mapper/AppointmentOrderMapper.xml` 的 `markPaid` 没有时间条件。超期等待扫描期间的首次付款实际返回 HTTP 200。开发中的容器回归还复现了重复付款冲突、外层事务未提交即释放 Redis，以及只回滚保存点时提交回调仍可能被执行。前两类状态写竞争原已有 MySQL CAS，补充的是截止谓词、重试合同和提交边界。

**风险边界。** 当前付款、主动取消、定时关闭均竞争待付行。已有 Redis 恢复任务与定期对账承担跨系统收敛。PET-006 中关于跨节点任务租约代次和过期预约预留遇到慢事务的问题仍属独立风险。

## 2. 时间合同与状态转换

- **来源和时区。** 创建订单、付款及定时关单通过 `OrderPaymentWindow` 取同一种 Clock。生产默认 `Clock.systemDefaultZone()`，保持与旧 `LocalDateTime.now()` 一致的 JVM 时区解释，可注入固定 Clock 进行测试。多实例需要统一 JVM 时区和校时，并保持与历史 `DATETIME` 的口径一致。例如原数据使用东八区时，各 JVM 使用 `-Duser.timezone=Asia/Shanghai`。
- **生成和存储。** 订单 `create_time` 及付款记录 `pay_time` 沿用 `DATETIME` 秒精度。新时间写入前显式截断到秒。截止由 `create_time + pettravel.order.payment-timeout` 推导，配置默认 `15m`，没有新增截止列。
- **临界语义。** 取得付款行锁后采样 `t`，先计算 `cutoff = t - timeout`，再向下截到秒。整秒的 `create_time` 与原始 cutoff 或其截断值比较，严格大于和小于等于的结果一致。付款要求 `create_time > cutoff`，自动关单要求 `create_time <= cutoff`。达到截止即禁止首次付款。测试覆盖截止前一微秒、相等、晚于截止以及持锁等待跨截止。
- **合法转换。** `WAIT_PAY(0)` 可以进入 `PAID(1)` 或 `CANCELLED(2)`，`PAID(1)` 可由管理员核销为 `COMPLETED(3)`。自动关闭仍使用 `CANCELLED`，没有新增状态码。本人对 `PAID` 或 `COMPLETED` 的合法重试返回原成功形状，保持状态和支付时间不变。他人、不可见、已取消或已超期的首次付款沿用 `409 / ORDER_STATUS_INVALID`。

## 3. 核心代码与逐行解释

[支付服务](../src/main/java/com/nfu/pettravel/service/impl/AppointmentOrderServiceImpl.java#L53) 在锁内读取和取时，首次支付用下面的 SQL 做最终判定。[Mapper 定义](../src/main/resources/mapper/AppointmentOrderMapper.xml#L56)

```sql
UPDATE appointment_order
SET order_status = 1,
    pay_time = :paidAt,
    update_time = :paidAt
WHERE id = :orderId
  AND user_id = :userId
  AND order_status = 0
  AND is_deleted = 0
  AND create_time > :expiredCutoff;
```

1. `UPDATE appointment_order` 只修改订单表，付款不重复占用库存。
2. `order_status = 1` 写入既有已支付状态。首次付款只允许从状态 0 转入。
3. `pay_time` 保存本次决策的整秒时间。 `update_time` 同步记录同一时刻。
4. `id` 命中目标订单主键；`user_id` 限制为 JWT 的服务端身份。
5. `order_status = 0` 保留条件状态更新。另一个事务已经付过或关闭时，当前更新不会跨越合法状态。
6. `is_deleted = 0` 允许更新有效记录。
7. `create_time > :expiredCutoff` 划定未到期一侧，等号归属自动关单。
8. 服务只把受影响行数为 1 视为首次支付成功；已付重复请求在加锁读取后直接返回。这里的行锁保证决策时间是在锁等待结束后取得，并让重复请求读取提交后的当前状态。

自动关单的 SQL 对同一订单使用 `order_status = 0 AND create_time <= :expiredCutoff`。主动取消只要求本人待付订单，过期后仍允许本人发起取消。状态更新影响 1 行时才回补 MySQL 库存并插入 `ORDER_RELEASE`，后续未赢得状态更新的请求直接返回既有 Boolean 契约。

## 4. 并发时序与事务边界

```mermaid
sequenceDiagram
    participant P as 付款请求
    participant M as MySQL 订单行
    participant C as 主动取消或自动关单
    participant R as Redis
    P->>M: TX SELECT FOR UPDATE（本人订单）
    Note over P,M: 获锁后取时，按 cutoff 执行首次付款
    alt 截止前付款先提交
        P->>M: 待付且未到期 → 已付，COMMIT
        C->>M: 待付 → 取消的条件更新影响 0 行
    else 取消或到期关单先赢得待付状态
        C->>M: 待付 → 已取消，回补 MySQL，写 ORDER_RELEASE
        C->>M: COMMIT
        C->>R: 释放库存，Lua 按订单去重
        P->>M: 锁内读到已取消，首次付款拒绝
    end
```

图中的各分支表示不同竞争结果。正常取消入口由独立 Spring Bean 打开 MySQL 事务；`increaseStock` 或任务写入失败会回滚订单状态、库存和任务。返回后若外层事务仍在运行，安排 `afterCommit`。该回调用 `REQUIRES_NEW` 读取 `ORDER_RELEASE` 凭据。外层提交但内层保存点已回滚时，凭据不存在，Redis 不变。释放成功后也用独立事务更新任务完成状态；故障则保留可重试凭据。 [Spring TransactionSynchronization](https://docs.spring.io/spring-framework/docs/current/javadoc-api/org/springframework/transaction/support/TransactionSynchronization.html) · [MySQL 锁定读](https://dev.mysql.com/doc/refman/8.4/en/innodb-locking.html)

## 5. 修改文件

| 文件 | 变更 |
| --- | --- |
| `src/main/java/com/nfu/pettravel/service/OrderPaymentWindow.java` | 统一时钟、配置窗口和 cutoff 计算 |
| `src/main/java/com/nfu/pettravel/service/impl/BookingTransactionServiceImpl.java` | 通过共享时钟按秒创建订单 |
| `src/main/java/com/nfu/pettravel/service/AppointmentOrderService.java`、`impl/AppointmentOrderServiceImpl.java` | 支付 Javadoc、付款事务、本人订单锁和成功重试 |
| `src/main/java/com/nfu/pettravel/mapper/AppointmentOrderMapper.java`、`src/main/resources/mapper/AppointmentOrderMapper.xml` | 本人锁定读、付款截止谓词和自动关闭专用 CAS |
| `src/main/java/com/nfu/pettravel/task/OrderTimeoutTask.java` | 共享截止计算和专用关单 |
| `src/main/java/com/nfu/pettravel/service/OrderCancellationService.java`、`impl/OrderCancellationTransactionService.java` | 区分关单与主动取消入口，复用状态及库存事务，安排提交后释放 |
| `src/main/java/com/nfu/pettravel/service/InventoryTaskService.java`、`impl/InventoryTaskServiceImpl.java` | 独立事务确认释放任务存在和提交完成状态 |
| `src/test/java/com/nfu/pettravel/service/OrderPaymentDeadlineMysqlRedisIntegrationTest.java`、`OrderPaymentWindowTest.java` | 真实 MySQL/Redis、HTTP、并发、回滚、补偿和时间测试 |
| `src/test/java/com/nfu/pettravel/service/AppointmentOrderServiceImplTest.java`、`BookingTransactionServiceImplTest.java` | 适配构造器，保留原测试及断言 |
| `docs/pet-007-order-payment-deadline.md`、`docs/superpowers/plans/2026-12-10-order-payment-deadline.md` | 技术说明和开发计划 |

## 6. 测试记录

| 阶段 | 实际执行 | 证据 |
| --- | --- | --- |
| RED | 初始 PET-007 容器套件 16 项，10 项失败，0 错误，0 跳过。出现过期 HTTP 200、重复付款冲突和外层事务提交前释放 Redis 等断言失败 | `pet007-red.log` |
| GREEN | 相关测试 25 项通过，其中初始容器套件 16 项。此阶段随后补测保存点与小数时间窗口 | `pet007-green.log` |
| 审查后 RED | 保存点回滚和亚微秒时长两个补充用例均按预期失败 | `pet007-review-red.log` |
| 最终回归 | 2026-12-10 15:29:00 +08:00，JDK 17.0.17、Docker Engine 29.9.1。 `mvnw.cmd -B -ntp clean verify` 成功打包。257 项通过，0 失败、0 错误、0 跳过 | `pet007-final-verify.log`、`target/surefire-reports` |
| 真实集成 | 原库存容器 4 项和新增订单容器 22 项均实际执行；新增 1 项时间计算单测。按测试类与用例名核对原有 234 项全数保留 | `TEST-com.nfu.pettravel.service.ExternalRedisMysqlInventoryIntegrationTest.xml`、`TEST-com.nfu.pettravel.service.OrderPaymentDeadlineMysqlRedisIntegrationTest.xml` |

日志位于工作树上一级。容器套件使用 MySQL 8.4、Redis 7.4、动态 HTTP 监听端口和合成 JWT 账号。测试不访问已运行的演示服务。HTTP 包含截止处 409、有效付款 200、重试 200 及他人付款 409。并发用例用并发闸门或观察 MySQL 等锁点推进时钟，核对订单状态、支付时间、MySQL 库存、Redis 库存和释放任务行。补偿用例持有真实 Redis 对账锁逼出 PENDING，解除后让任务到期并运行原补偿和对账，验证库存守恒及重放不再次增加库存。

订单容器测试使用 2 分钟配置，以验证支付和扫描确实共用非默认窗口。三个关键结果如下。

| 场景 | MySQL 订单 / 库存 | Redis 库存 / 持久任务 |
| --- | --- | --- |
| 付款或重试成功 | 已付，库存为 2，支付时间只写一次 | 库存为 2，释放任务 0 条 |
| 待付关闭且 Redis 被对账锁暂时阻塞 | 取消，库存由 2 回升至 3 | 初次库存为 2、任务 PENDING。恢复与对账后库存为 3，唯一任务 SUCCEEDED；重放库存仍为 3 |
| 保存点回滚而外层提交 | 待付，库存仍为 2 | 库存仍为 2，释放任务 0 条 |

## 7. 遗留风险与交付边界

- 应用时钟不是跨节点共识时钟。生产需要同一 JVM 时区、可靠校时，并在历史 DATETIME 的实际时区明确后部署。配置窗口只在请求／扫描时推导；修改窗口会同时影响仍待付的旧订单。
- 锁定读引入一次 MySQL 往返并取得行锁。订单高负载下的锁等待、回调额外连接与容量尚需在目标环境压测。付款与关单的准确性不依赖 Redis 瞬时可用。
- 任务租约代次和跨实例故障注入不属于本次改动。真实支付、退款、取消原因区分、场次库存与生产发布也不在本次范围。
- 修改处补充 API、时间和 Mapper 的 Javadoc 及业务约束说明。其他包的全仓规约整治单独审查。[阿里巴巴 Java 开发手册](https://github.com/alibaba/p3c/blob/master/p3c-gitbook/%E7%BC%96%E7%A8%8B%E8%A7%84%E7%BA%A6/%E6%B3%A8%E9%87%8A%E8%A7%84%E7%BA%A6.md)

## 8. 面试知识点与 10 道复习题

对应知识点有条件 UPDATE、行锁与当前读、时间边界与存储精度、REST 幂等、事务传播与保存点、提交后回调、跨库一致性、持久任务、Redis Lua 和 Testcontainers。

| 题目 | 参考要点 |
| --- | --- |
| 1. Java 先读取待付状态再普通 UPDATE，为什么不足以保证并发安全？ | 两个线程都可能读到旧状态。写操作原子校验旧状态与截止，受影响行数判定谁成功。 |
| 2. 已有 SQL 条件更新，为什么付款还要先取得行锁？ | 时间需要在锁等待结束后采样，并为幂等分支读取最新状态。最终写入仍检查全部条件。 |
| 3. 为什么到期时恰好相等归给关单？ | `>` 与 `<=` 划分正反互补区间，任意时刻有明确规则。 |
| 4. 为什么先减 Duration 再截断时间？ | 预先截断可能改变实际支付窗口；只截断 cutoff 后，与整秒创建时间的比较结果保持一致。 |
| 5. 支付更新为 0 行时有哪些可能？ | 订单不可见、状态已变更、已删除或已到期；有效本人已付重试由锁内分支确认。 |
| 6. 主动取消与自动关单为何只归还一次库存？ | 两者竞争同一个待付状态。CAS 获胜者与 MySQL 加回、释放任务在同事务。Lua 按订单去重重放。 |
| 7. 为什么跨 MySQL 和 Redis 的操作放在事务边界两侧？ | MySQL 回滚不能撤销 Redis Lua。提交后释放加持久任务支持失败后补偿。 |
| 8. 外层提交时，什么情况下取消操作实际上没提交？ | 嵌套事务回滚到保存点，外层可提交；回调依据独立读到的持久释放任务来确认。 |
| 9. 为什么完成状态回写需要新事务？ | 提交后回调仍可能关联已提交的资源，独立事务确保更新有实际提交边界。 |
| 10. 为什么 Mock 或 H2 不能替代这个并发套件？ | 它们无法证明 InnoDB 的实际行锁、MySQL 时间比较、Redis Lua 幂等和故障后的跨系统收敛。 |
