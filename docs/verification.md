# 验证指南

## 自动化回归

先确认 Docker Desktop 已启动，终端显示 Docker Server 版本。在仓库根目录运行以下命令。

```powershell
$env:JAVA_HOME = 'C:\Program Files\Java\jdk-17'
docker version
.\mvnw.cmd -B -ntp clean verify
python .\scripts\verify-surefire.py
```

Maven Wrapper 使用 JDK 17。汇总脚本使用 Python 3，校验 Surefire 报告中失败、错误和跳过均为 0，并要求至少四项真实 MySQL/Redis 集成测试。GitHub Actions 采用同一门禁。运行结果见 `target/surefire-reports`，不要用旧报告佐证新提交。

| 验证方式 | 覆盖范围 |
| --- | --- |
| JUnit、Mock 与 H2 | DTO、权限、订单状态、工具边界、RAG 与中文确定性案例 |
| Testcontainers | 隔离 MySQL 8.4、Redis 7.4、Flyway 及真实库存并发和补偿 |
| 本地 HTTP 协议替身 | 模型协议、工具消息、Embedding、超时、重试和响应校验 |
| 启动和冒烟脚本 | JDK 启动、开发库迁移、OpenAPI、账号权限、实际 HTTP、WebSocket、MySQL/Redis 库存和 AI 降级 |
| 真实外部服务联调 | 独立记录实际提供商、凭据、请求规模、结果和人工质量。当前待办 |

## 人工验收顺序

1. 按 [开发指南](development.md) 启动并打开接口文档。
2. 运行本地冒烟，核对实际输出中的四个 PASS 项和演示登录文件。
3. 用普通用户登录查看本人信息、宠物和热门路线。用管理员账号执行管理接口，确认权限不同。
4. 运行 [AI 评测命令](ai-evaluation-and-index.md#中文评测及复现)。有获准的真实服务时，另建联调记录。
5. 复现失败时记录提交号、环境、请求路径、预期和实际状态，以及脱敏日志。回归报告以同一提交为基准。

## 验收记录

2026-12-10 在 Windows、JDK 17.0.17、Docker Engine 29.9.1 上，以本地 `31e90ff` 业务代码为基线执行交付验证。

| 检查 | 实际结果 |
| --- | --- |
| `mvnw.cmd -B -ntp clean verify` | 233 项通过，0 失败、0 错误、0 跳过，产出 Spring Boot JAR |
| Docker 集成套件 | 4 项全部运行，验证真实 MySQL/Redis |
| Surefire 门禁 | 接受实际通过的报告，拒绝缺失报告、Docker 套件未运行及集成用例被跳过三种场景 |
| 本地启动 | 两个隔离容器健康，Flyway 应用 8 项迁移，Tomcat 在回环端口启动 |
| 页面 | Knife4j、Swagger UI 和 OpenAPI JSON 均 HTTP 200 |
| 演示隔离 | 冒烟脚本在任何写入前拒绝启动标记不匹配的实例；使用当前启动实例的四项冒烟均通过 |
| 本地功能冒烟 | 注册登录、管理员隔离、JWT 撤销、宠物与路线、WebSocket 新订单通知、重复预约拦截、取消恢复、支付/完成通过 |
| 库存 | 实际核对 MySQL 与 Redis。初始 3，预约后 2，取消后 3，另一次预约完成后 2 |
| AI | 两个路线入口验证无模型降级，知识问答返回配置状态。真实 AI、OSS 与支付网关待专项验收 |
| GitHub Actions | 工作流已在交付分支准备，远程工作流尚无运行记录 |

本机 Flyway 成功迁移演示库，并提示 MySQL 8.4 超出当前 Flyway 版本声明的已测试范围。部署前应在目标数据库版本上验证迁移和回滚。

### 用户网页验收

2026-12-10 在独立前端分支运行 `clean verify`，234 项通过，0 失败、0 错误、0 跳过，含 4 项真实 MySQL/Redis 集成测试。新增回归覆盖订单查询按所属用户隔离、排除逻辑删除数据并按游标继续读取。演示冒烟验证了网页入口、未登录不能查单及其他用户的订单不会出现在管理员的个人列表。

使用本机 Chrome 在 1440 × 1000 与 390 × 844 完成网页走查，项目使用独立 MySQL/Redis 演示容器。通过注册、路线搜索、宠物新增与编辑、预约、刷新后查单、取消、演示支付、AI 降级、知识问答配置状态和退出登录，手机尺寸下页面无横向溢出。AI 外部服务的验证范围与前述记录一致。
