# PET-009 场次模式切换隔离演练

执行日期 2026-12-12，Asia/Shanghai。应用基线 `fcb728c`，旧版对照 `65b8ceb`，分支 `codex/pet-009-payments`。两套演练各使用一次性 MySQL 8.4、Redis 7.4 和随机回环端口，测试账号和密钥为临时生成或隔离占位。应用支付调用为基线自带的演示支付。容器在演练后回收。

## 基线回归

`mvnw.cmd -o -B -ntp clean verify` 运行在 Java 17。306 项通过，失败、错误和跳过均为 0。原四套验收报告分别记录 MySQL 迁移 6 项，MySQL/Redis 旧库存 4 项、支付及关单 22 项、场次库存及 API 36 项。使用 `scripts/verify-surefire.py` 核验。Docker 29.9.1 通过 JVM 测试参数 `-Dapi.version=1.44` 兼容当前 Testcontainers 客户端，仓库配置未变更。

## 主演练

| 场景 | 真实观察 |
| --- | --- |
| LEGACY 准备 | 实际建立三笔路线订单。一个历史取消在 MySQL 提交，Redis 锁阻止即时释放，留下 `session_id IS NULL` 的 `PENDING` 路线释放任务。此时 MySQL/Redis 路线库存分别为 6 和 5。 |
| 切换失败保护 | 尚未执行 V20261211.99 时，`SESSION` 以“预约模式与数据库订单唯一约束不匹配”拒绝启动。迁移前 `DISABLED` 的两个预约入口均返回 409，历史订单仍可查询，没有多写订单。 |
| 切换成功 | 停止旧进程后，显式加载 `db/migration` 和 `db/session-cutover`。V20261211.99 成功，旧全范围唯一索引移除，新旧两套专用索引存在。 `SESSION` 启动，旧路线预约返回 40904。 |
| 历史订单与旧任务 | 历史记录保持空场次与空金额。演示支付未改变库存。释放互斥后，切换前任务进入 `SUCCEEDED`，Redis 路线库存追至 MySQL 的 6。另一个历史订单在 SESSION 中取消，MySQL/Redis 路线库存均变为 7，两个场次均保持 2。 |
| 新场次订单与库存 | 同一路线两个场次的起始库存均为 2。第一场下单并演示支付，场次库存降至 1，金额快照为 35 CNY。第二场下单再取消后恢复 2，第一场仍为 1，旧路线仍为 7。场次释放任务保存对应场次 ID。 |
| 切换后暂停与旧版本 | 同一制品在已切换索引上使用 LEGACY 被拒绝，DISABLED 成功启动并拒绝新增预约，仍能读取历史订单。真正的 `65b8ceb` 对照制品在保持 Flyway 校验时拒绝启动，日志显示 `Detected applied migration not resolved locally: 1`，对应新部署使用的 B1 基线。 |
| 已写入场次后的回退限制 | 同一用户在同一路线已有两笔合法场次有效订单。MySQL 分组检查的计数为 2，若直接恢复旧索引将冲突。该库保留切换结构到销毁，旧制品没有绕过 Flyway 连接并处理这些订单。 |

## 独立回退演练

另一套数据库保留一笔待付历史路线订单。先以 DISABLED 执行 V20261211.99，再核对场次、场次订单、场次任务和场次 Redis Key 都为空。在旧进程退出后，使用隔离目录下的新增 Flyway 迁移恢复 `uk_order_user_route_active`。同一制品回到 LEGACY，历史订单 ID、状态及查询均保持。

进一步使用真正的 `65b8ceb` 制品启动。在此受控试验中，由外部迁移步骤管理已验证的兼容 Schema，旧应用自身 Flyway 关闭。旧制品成功读取和取消原历史订单，同一笔路线库存的 MySQL 和 Redis 均恢复到 2。临时恢复脚本没有进入产品迁移目录，也没有编辑已执行的历史脚本。

这项回退依赖尚无任何场次数据或可能产生场次操作的在途工作。产生场次订单后应保留具备双库存归属能力的制品，先切到 DISABLED 暂停新预约并向前修复。旧版 `OrderCancellationTransactionService` 在关单后固定调用 `routeMapper.increaseStock`，旧版 `OrderCancellationService` 固定调用路线 Redis 恢复，绕过版本门禁会破坏库存归属。

```mermaid
flowchart TD
    A[LEGACY 保护历史订单] --> B[摘流旧写入并停止旧实例与定时任务]
    B --> C[确认在途写入结束并进入 DISABLED]
    C --> D[核对双唯一约束并执行 V99]
    D --> E[保持两处 Flyway 路径并启用 SESSION]
    D --> F[未产生场次数据时可核验向前恢复旧索引]
    E --> G[已有场次写入时保留双归属制品]
    G --> H[必要时 DISABLED 后向前修复]
```

## 发布边界

- 演练按进程串行，先确认前一个 JVM 退出，再启动下一版本，未启动两个同时写入的应用。真实发布还需在入口、数据库写入凭据和部署编排层隔离不兼容制品。应用启动索引门禁不能替代对已经运行的旧版本做停止和摘流。
- 检查应用 readiness 和模式门禁 result，不能以 HTTP 端口开始监听为切换完成信号。 `DISABLED` 会关闭新增预约，原有支付、取消及恢复作业仍可处理。
- 旧 Redis Key 在所有相关历史订单和库存任务结束前保留。新旧命名空间以 `session_id` 为空与否路由，保留兼容期备份及回滚检查。回到旧全范围索引前需检查合法活跃订单是否满足其真实约束。
- 真实生产备份副本、入口摘流、在线数据库权限隔离及多实例调度交接仍需发布前演练。旧制品的关闭 Flyway 启动仅在独立、验证过的无场次写入数据库演练。

## 证据与复现

| 证据 | 文件 |
| --- | --- |
| Java 17 全量回归与 Surefire 汇总 | `baseline-maven.log` |
| 主演练模式启动、HTTP 与 MySQL/Redis 断言 | `rehearsal-cutover.log` |
| 迁移前/后预期失败和旧二进制校验失败 | 主演练目录的 `02-session-before-migration.log`、`05-legacy-after-migration.log`、`07-old-binary-flyway.log` |
| 无场次写入情况下的回退及对照制品 | `rehearsal-prewrite-rollback.log` |
| 独立执行器 | `rehearse-cutover.ps1`、`rehearse-cutover.cjs`、`rehearse-prewrite-rollback.ps1` |

以上工件位于本地 `PET-009-evidence` 目录。脚本使用固定版本的本地镜像、通过 Java 17 构建的两个 JAR 和 Node/PowerShell，通过随机容器名与标签确认清理范围。仓库业务源码、应用配置和历史 Flyway 脚本与 `fcb728c` 一致。
