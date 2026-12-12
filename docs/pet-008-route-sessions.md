# PET-008 路线场次与独立库存

开发基线 `65b8ceb`。历史订单和库存任务保留路线级归属，新订单以实际场次为归属。时间冲突按同一只宠物的半开时间区间判断。存在待付、已付或已完成订单时可停售，整场取消另按状态和订单校验。订单支付截止继续沿用 PET-007，截止持久化单独登记为技术债。

## A · 兼容扩展

- `RouteSession`、`RouteSessionStatus` 与 `RouteSessionMapper` 描述一条路线下可独立定价及计库存的实际场次。日期与场次快照按 UTC 整秒保存。
- Flyway `B1` 支持纯空库启动。已有迁移的库继续使用原历史，尚未接管的旧基线校验后从版本 0 迁移。新增版本 `20261211.01–.03` 建表并添加订单、任务的可空字段。历史场次、日期和金额均没有回填。
- 新订单快照记录场次 ID、UTC 出发与结束时间、路线名称、成交金额和 CNY 币种。路线与场次复合外键约束归属。旧唯一索引保留，并预置历史路线去重和同宠物同场次去重两套唯一索引。旧索引的移除留在后续的受控切换。
- A 不开放新的预约入口，不改变旧库存路径。原有 Flyway 脚本保持原校验和。

真实 MySQL 8.4 的 6 项迁移测试已通过，覆盖纯空库、无历史旧库、有历史旧库、约束、场次唯一性和旧路线唯一性。RED 先验证了缺少场次迁移时六项测试会失败。日志为工作树父目录的 `pet008a-migrations-red.log`、`pet008a-migrations-final.log`。Flyway 10.20.1 的 MySQL 8.4 支持范围提示仍存在。

Java 17 全量 `clean verify` 执行 264 项，0 失败、0 错误、0 跳过。保留两套真实 MySQL/Redis 库存及支付回归的 26 项测试。日志为 `pet008a-full.log`。

旧制品缺少 B1 脚本，在 B1 创建的新库上启动 Flyway 校验会拒绝。回退旧制品只能使用确认过的兼容 Schema 及受控关闭应用内 Flyway 的配置。旧二进制启动与回滚演练属于部署门禁，本阶段验证了历史 SQL 和旧业务回归。

Java 及数据库知识点包括枚举状态转换、MyBatis-Plus 实体映射、Flyway 基线与校验和、MySQL 生成列、复合外键和唯一键的 NULL 语义。

## B · 写入切换门禁

1. 默认 `pettravel.sessions.booking-mode=LEGACY`。旧入口继续运行，启动时核对原唯一索引仍在。
2. 切换前部署双归属制品，使用 `DISABLED` 暂停所有新增预约，停止旧版本的入口及定时作业，确认在途旧操作已完成。历史库存键及任务保留。需要时在入口或数据库权限层隔离旧实例。
3. A 的脚本从 `classpath:db/migration` 默认加载。只有受控切换才额外加入 `classpath:db/session-cutover`，应用迁移 `V20261211.99`。脚本移除旧全范围唯一索引，两套新唯一约束仍在。使用新制品运行的切换库须继续包含该目录以进行 Flyway 校验。
4. 正常发布时在 B、C、D 都验收后切到 `SESSION`，启动时验证新索引存在且旧索引已移除。此模式仅接受场次新预约，旧入口返回需要选场次的冲突。紧急暂停时使用 `DISABLED`，历史订单仍可正常处置。
5. 有场次订单、预留或任务时，使用认识场次归属的制品修复或回退。没有这些数据且仍需返回旧制品时，应使用审批后的向前迁移恢复原索引，再实测兼容启动。以后重新切换需要新的迁移版本。Redis 旧键只在对应历史订单和任务耗尽后人工归档。

预约依次取得宠物写锁、路线共享锁和场次写锁。在 READ COMMITTED 事务内读冲突订单，检查仍有效的 Redis 预留，再按状态、UTC 截止和可用库存扣减 MySQL，并写入订单快照与确认任务。时间冲突跨路线判断，历史无出行时间的订单没有可核对的区间。待支付订单在实际取消或关闭前继续占用场次名额。

已提交订单用其 `session_id` 决定取消、自动关单和持久化任务的恢复范围。场次库存对账取 Redis 令牌与场次行锁，等未决预留处理完后从 MySQL 同步绝对库存。重复恢复不会累加库存。历史订单继续使用旧 Redis 命名空间，单条旧路线扫描异常也不会阻断场次扫描。

两种库存分别使用 `pettravel:inventory:{routeId}:…` 与 `pettravel:session-inventory:{sessionId}:…`。待执行的旧任务沿用旧路线维度，发现任务或预留与订单归属不一致时保留现场供核查。

Java 17 全量 `clean verify` 执行 285 项，0 失败、0 错误、0 跳过。15 项场次库存 MySQL/Redis 测试实际执行，覆盖跨路线重叠竞争、相邻场次、同场次防超卖、不同宠物并发、库存隔离、历史快照、支付时限和释放重试。原有 26 项 MySQL/Redis 测试全部保留。详见 `pet008b-full-final.log`。

## C · 运营与预约界面

| 接口 | 行为 |
| --- | --- |
| `GET /api/admin/routes/{routeId}/sessions` | 按 ID 倒序查询场次，每页最多 100 条。以最后一个 ID 作为下一页的 `before`。 |
| `POST /api/admin/routes/{routeId}/sessions` | 保存草稿。请求给出含时区的 `startsAt`、`endsAt`、`bookingDeadlineAt`、`price` 和 `totalStock`。 |
| `GET /api/admin/sessions/{sessionId}` | 查询运营状态、总量、余量、库存就绪和有效订单数。 |
| `PATCH /api/admin/sessions/{sessionId}` | 更新允许编辑的字段。库存容量大于等于已占用名额，有效订单存在时冻结日程。 |
| `POST /api/admin/sessions/{sessionId}/publish` | 进入可售运营状态。MySQL 持久化对账任务后初始化 Redis，并等库存就绪才对用户展示。 |
| `POST /api/admin/sessions/{sessionId}/stop-sales` | 停售并保留原订单的支付、主动取消与履约行为。 |
| `POST /api/admin/sessions/{sessionId}/cancel` | 出发前取消场次，拒绝取消存在待付、已付或已完成订单的场次。 |
| `GET /api/route/{routeId}/sessions?date=YYYY-MM-DD` | JWT 用户按北京时间筛选出发日。响应含新旧预约开关和最多 50 个可售场次。 |
| `POST /api/sessions/{sessionId}/book` | JWT 用户提交 `{"petId":"123"}`。服务端生成金额快照，回执包含精确的字符串 ID。 |
| `GET /api/order/mine` | 增加场次、时间、路线名称和成交金额快照，历史订单保留空值及旧展示。 |

状态编码为草稿 0、已发布 1、停售 2、取消 3、结束 4。已发布或停售的场次到达结束时间后对外展示为结束。预约截止前后由后端判断。发布或调整开放场次的日程时，预约截止与出发之间保留完整的 PET-007 支付窗口。

管理端和下单共享场次锁。停售胜出后，新预约即使已有 Redis 预留也必须回滚。预约先成功时，停售接手已提交的库存与订单状态。发布与容量更新把对账和修改一同提交，暂时关闭尚未完成库存同步的场次。停售库存变更后，已在途预留仍由过期扫描清理。管理员接口读取数据库中的当前权限。

周期对账也覆盖停售场次。多实例复用同一持久对账任务时，旧工作线程的完成通知可能与重新领取交错。周期对账补足场次恢复，任务领取代次校验单独登记为技术债。立即可执行的对账时间按整秒入库，避免数据库舍入推迟首轮领取。

网页通过 `/travel/index.html` 进入。在探索路线中选日期、场次、宠物，提交后跳到我的订单，可刷新核对成交快照。默认 LEGACY 模式仍沿用旧入口。DISABLED 模式同时关闭两种下单入口，保留历史订单处置。管理员通过现有 Swagger UI 调用新增运营接口。

C 的 13 个新增容器用例覆盖鉴权、日期边界、价格篡改、快照、停售竞争、容量调整、发布故障和恢复。Java 17 全量 `clean verify` 执行 298 项，0 失败、0 错误、0 跳过，保留 B 的全部 285 个测试名称。四个真实容器套件分别执行 6 项迁移、4 项旧库存、22 项订单付款及 28 项场次测试。详见 `pet008c-full-final.log`。`pet008c-red.log`、`pet008c-focused.log` 和 `pet008c-periodic-red.log` 分别保留了接口缺失、停售预留遗漏和停售容量周期对账遗漏的复现。

独立 MySQL/Redis 容器中的桌面浏览器冒烟验证了账号登录、日期筛选、场次预约、订单刷新与取消。核验 MySQL 中的订单金额和场次，发现预约与取消只增减所选场次，第二个场次保持原有 Redis 库存。浏览器冒烟日志为 `pet008c-browser.log`，移动端模式切换以模拟 HTTP 验证。

## 库存归属与数据关系

```mermaid
erDiagram
    CAMP_ROUTE ||--o{ ROUTE_SESSION : schedules
    CAMP_ROUTE ||--o{ APPOINTMENT_ORDER : references
    ROUTE_SESSION o|--o{ APPOINTMENT_ORDER : fulfilled_by
    SYS_USER ||--o{ PET_INFO : owns
    PET_INFO ||--o{ APPOINTMENT_ORDER : travels
    ROUTE_SESSION o|--o{ INVENTORY_COMPENSATION_TASK : reconciles
    ROUTE_SESSION {
        bigint id PK
        bigint route_id FK
        datetime starts_at
        datetime ends_at
        datetime booking_deadline_at
        decimal price
        int total_stock
        int available_stock
        int status
        boolean inventory_ready
    }
    APPOINTMENT_ORDER {
        bigint id PK
        bigint route_id FK
        bigint session_id FK
        bigint pet_id
        decimal order_amount
        char currency
        datetime session_starts_at
        datetime session_ends_at
        string route_title_snapshot
        int order_status
    }
    INVENTORY_COMPENSATION_TASK {
        bigint id PK
        bigint order_id
        bigint route_id
        bigint session_id
        string task_type
        string task_status
    }
```

图中宠物所有权及任务库存归属为业务关联。MySQL 通过 `(session_id, route_id)` 外键约束订单的场次归属。补偿任务允许引用事务未成功创建的订单，`order_id` 可以是预扣编号，独立对账任务使用场次编号。旧订单的 `session_id` 与快照字段保持 NULL。

## 场次预约事务与并发时序

```mermaid
sequenceDiagram
    participant A as 预约请求 A
    participant B as 同宠物预约 B
    participant R as Redis 场次库存
    participant M as MySQL
    A->>R: 预扣场次 X
    B->>R: 预扣场次 Y
    A->>M: 宠物 FOR UPDATE
    B->>M: 同一宠物 FOR UPDATE，等待 A
    A->>M: 路线 FOR SHARE，场次 X FOR UPDATE
    A->>R: 验证预留仍有效
    A->>M: 核对截止与冲突，扣减并写订单和任务
    M-->>A: 提交
    B->>M: 取得宠物锁，查询已提交预约
    A->>R: 确认成功，必要时由任务重试
    alt 时段重叠
        M-->>B: 拒绝并回滚
        B->>R: 核实无订单后恢复 Y 的预留
    else 时段相邻或不重叠
        B->>M: 验证场次 Y 并提交
        B->>R: 确认 Y 的预留
    end
```

1. [SessionBookingService](../src/main/java/com/nfu/pettravel/service/SessionBookingService.java) 在外部事务之外执行 Redis 预扣，再调用由 Spring 代理管理的 MySQL 事务。发生提交结果不明的异常时，按真实订单确认或恢复预留。
2. [SessionBookingTransactionService](../src/main/java/com/nfu/pettravel/service/SessionBookingTransactionService.java) 按宠物、路线、场次顺序加锁。等待结束后在当前时刻重新验证场次，判断 `existingStart < newEnd && existingEnd > newStart`，并用带条件的更新扣减库存。
3. [OrderCancellationTransactionService](../src/main/java/com/nfu/pettravel/service/impl/OrderCancellationTransactionService.java) 先锁定场次路径的库存行，再以合法订单状态争抢取消。胜出者在同一事务恢复 MySQL 名额、保存持久任务。支付只操作订单，不在取得订单锁后反向取得场次锁。
4. [SessionInventoryReconciliationService](../src/main/java/com/nfu/pettravel/service/SessionInventoryReconciliationService.java) 通过独立事务同步已提交库存。预扣仍在途时暂缓对账，补偿作业继续重试。

路线下架或场次停售只影响新预约，已形成的订单依自身状态和 PET-007 支付时限处理。场次出发、结束与预约截止按 UTC 整秒比较，日期检索和网页显示按 Asia/Shanghai。截止时刻相等即不可预约。订单创建时钟与支付截止算法继续沿用 PET-007。

## Java 后端复习题

| 题目 | 复习线索 |
| --- | --- |
| 为什么 Redis 存量判断和 MySQL 条件更新都需要？ | Redis 承接高并发预扣，MySQL 约束最终可提交的库存和业务状态。 |
| 为什么同一只宠物在不同场次也要锁同一条宠物记录？ | 两次预约竞争的是跨场次的时段约束，仅锁各自场次无法让冲突检查串行化。 |
| 为什么要在取得宠物锁后读有效订单？ | 等待期间另一个事务可能已经提交，READ COMMITTED 使后续查询看到该提交。 |
| 为什么上午十点结束和十点开始可以相邻？ | 冲突使用两个严格不等式，半开区间在接触端点不相交。 |
| 为什么取消先取场次锁，支付只取订单锁？ | 固定锁顺序降低反向等待，订单状态 CAS 决定支付与取消谁可以胜出。 |
| 为什么用生成列和数据库唯一约束保证有效预约去重？ | 应用层查询与写入之间存在竞争，数据库约束直接保护所有写入源。 |
| 为什么旧订单保留可空场次字段？ | 历史出行日期和金额无可靠来源，保留 NULL 能维持正确库存归属。 |
| 订单支付与预约截止有哪些区别？ | 支付以订单创建时间和窗口为准，预约以场次预设的截止时间为准。 |
| 为什么订单要保存价格、路线名称和时间快照？ | 管理员后续修改配置时，订单仍展示成交时的事实。 |
| Redis 恢复如何应对任务重复执行？ | 从已提交的 MySQL 可用库存计算绝对值，在令牌和场次锁保护下同步。 |
| 为什么本地时区不能直接用于持久化场次？ | UTC 比较可消除 JVM 所在时区差异，显示与日期筛选再按业务时区转换。 |
| 为什么订单和补偿任务要在同一个事务提交？ | 提交前两者共同回滚，提交后即使 Redis 暂时不可用仍保留可恢复任务。 |
