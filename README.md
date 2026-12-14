# PetTravel（携宠游）后端

基于 Spring Boot 3 的携宠出游路线预约管理系统后端，围绕路线预约、订单流转及并发库存一致性开展实现与测试。

- [本地启动与接口体验](docs/development.md)
- [当前进度与项目路线图](docs/roadmap.md)
- [验证流程与结果](docs/verification.md)
- [贡献与 PR 提交指南](CONTRIBUTING.md)

## 技术栈

Java 17 · Spring Boot 3.5.16 · Spring AI 1.1.8 · MyBatis-Plus · MySQL · Redis / Lua · JWT · WebSocket · Flyway · 阿里云 OSS · Apache POI · JUnit 5 / Testcontainers

## 已实现功能

- **用户与宠物**：注册、登录、JWT 认证、角色权限校验；宠物信息维护与预约资格校验。
- **路线与订单**：热门路线查询、管理员创建和修改路线、预约下单、订单支付、主动取消、超时取消与导出超时订单。
- **库存处理**：Redis Lua 原子预扣，MySQL 事务扣减与订单落库；数据库失败触发补偿，提交后确认 Redis 预扣。
- **一致性恢复**：持久化库存恢复任务、幂等释放、定时重试与 Redis/MySQL 库存对账。
- **通知与上传**：WebSocket 管理端订单通知、图片上传至阿里云 OSS。
- **AI 路线推荐**：从本人宠物与真实路线候选出发，调用 Spring AI 排序并验证返回 ID；缺少配置、超时或非法响应时明确降级。默认关闭真实模型调用，详见 [配置与核心调用链](docs/ai-route-recommendation.md)。

模型协议联调、HTTP 总时限与手动真实冒烟流程见 [PET-AI-002 接入说明](docs/ai-provider-integration.md)。自动化测试只使用 Mock/本地 HTTP，真实提供商验证需另行记录。

只读业务 Tool Calling 入口为 `POST /api/ai/routes/recommend/tools`，由模型选择查询本人宠物和真实路线，Java限制权限、调用次数及总时限。架构、时序和初学者说明见 [PET-AI-003](docs/ai-tool-calling.md)；真实提供商工具联调尚未验证。

宠物出行知识问答入口为 `POST /api/ai/knowledge/ask`。使用独立语料和内存向量索引，回答附可核对的来源。配置、接口和资料维护见 [PET-AI-004](docs/ai-knowledge-rag.md)。

中文评测、索引预热与恢复、模型配置及观测指标见 [PET-AI-005](docs/ai-evaluation-and-index.md)。

> 当前实现的是**按路线维度的库存与预约**，尚未实现同一路线按日期/场次独立库存。JWT 已通过数据库 auth_version、当前账号状态与角色执行动态权限校验，详见 [动态撤权说明](docs/jwt-revocation.md)。

## 关键实现

1. **预约事务**：`BookingOrchestrator` 串联 Redis 预扣、MySQL 事务扣库、确认与异常补偿。
2. **防重复与取消**：数据库唯一约束限制活跃重复预约；取消通过条件更新与库存恢复保证幂等。
3. **恢复与对账**：恢复任务记录待处理状态；路线级 Redis 锁与 MySQL 行锁协调库存重建。
4. **接口安全**：JWT 拦截 `/api/**` 的受保护接口，每次读取数据库当前账号状态、角色和版本；WebSocket 握手及每次管理通知推送前执行相同校验。禁用、角色和密码变更通过受控用户 Service/Mapper 原子递增版本，暂不新增 HTTP 管理接口。

库存实现与数据库迁移细节见 [库存一致性说明](docs/inventory-consistency-runbook.md)。

## 快速启动

准备 JDK 17 和 Docker Desktop，在仓库根目录打开 PowerShell。

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File .\scripts\start-local.ps1
```

应用启动后打开 [PetTravel 网页](http://127.0.0.1:18080/travel/index.html) 或 [接口调试页](http://127.0.0.1:18080/doc.html)。在第二个 PowerShell 窗口用 `powershell -NoProfile -ExecutionPolicy Bypass -File .\scripts\smoke-local.ps1` 创建并检验演示数据。完整步骤见 [本地开发指南](docs/development.md)。

场次、模拟支付、退款和交易管理可按 [PET-009 本地交易演示](docs/pet-009-local.md) 在隔离环境体验。完整验证见 [PET-009 交付记录](docs/pet-009-delivery.md)。

## 手动连接自备依赖

要求：JDK 17、MySQL 8.x、Redis 7.x、Maven（可使用仓库自带的 `mvnw.cmd`）。涉及 OSS 上传时需要有效的 OSS 配置。

1. 新建数据库 `pet_travel_db`，导入 [基础结构](docs/mysql-baseline.sql)。该基础结构用于**全新测试/开发数据库**，不适用于覆盖已有业务库。
2. 通过环境变量设置本地数据库凭据、JWT 密钥和 OSS 配置。`src/main/resources/application.yml` 只读取环境变量，不存储真实凭据。
3. 在项目根目录运行：

```powershell
.\mvnw.cmd spring-boot:run
```

主要环境变量如下（请使用自己的本地配置，不要提交真实值）：

| 环境变量 | 说明 |
| --- | --- |
| `DB_URL`、`DB_USER`、`DB_PASSWORD` | MySQL 连接地址、用户和密码 |
| `REDIS_HOST`、`REDIS_PORT`、`REDIS_PASSWORD` | Redis 连接配置，密码可为空 |
| `JWT_SECRET` | 至少 32 字节的随机密钥，必须设置 |
| `ALIYUN_OSS_ENDPOINT`、`ALIYUN_OSS_BUCKET_NAME` | OSS 服务地址及 Bucket |
| `ALIYUN_OSS_ACCESS_KEY_ID`、`ALIYUN_OSS_ACCESS_KEY_SECRET` | OSS 身份凭据；运行时必须设置，不要公开 |
| `FLYWAY_ENABLED` | 默认 `true`，由 Flyway 管理迁移 |

新建开发库先导入基础结构，再让 Flyway 执行后续迁移。**对已有数据库进行升级前**，先备份并执行只读 [数据库预检查](src/main/resources/db/predeploy/PRECHECK_V20260822.sql)，不要直接导入基础结构覆盖现有表。

模型验收的选型、费用和离线结果见 [PET-AI-006 接入报告](docs/pet-ai-006-delivery.md)，隔离启动及显式授权流程见 [真实模型验收手册](docs/pet-ai-006-runbook.md)。

## 测试与构建

```powershell
.\mvnw.cmd test
.\mvnw.cmd -DskipTests package
```

`src/test/resources/application.yml` 为 H2 测试提供隔离配置。`BookingConcurrencyIntegrationTest` 使用内存库存网关测试并发预约和事务行为；`ExternalRedisMysqlInventoryIntegrationTest` 使用 Testcontainers 启动真实 MySQL 与 Redis，Docker 不可用时会跳过。测试用例存在不等于当前环境已通过全部测试，请以本地实际执行结果为准。

## 接口说明

- 登录：`POST /api/user/login`；注册：`POST /api/user/register`。
- 热门路线：`GET /api/route/hot`；预约：`POST /api/route/book/{routeId}`。
- AI 路线推荐：`POST /api/ai/routes/recommend`，需要有效 JWT。
- 支付与取消：`POST /api/order/{orderId}/pay`、`POST /api/order/{orderId}/cancel`。
- 管理员 WebSocket：`/ws/admin`，需要有效的管理员 JWT。

接口详情以 Controller 为准。本仓库主要展示后端服务、数据库迁移、库存一致性及测试实现，不包含完整的用户端页面。
