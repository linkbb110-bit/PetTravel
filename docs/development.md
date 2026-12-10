# PetTravel 本地开发与演示

本指南适用于包含 PET-AI-005 的交付分支。使用 JDK 17、Docker Desktop 的 Linux 容器和仓库里的 Maven Wrapper。首次执行可能下载 Docker 镜像及 Maven 依赖。

## 启动服务

打开 PowerShell，进入本指南所在仓库的根目录。在这台机器上可以使用已安装的 JDK。

```powershell
$env:JAVA_HOME = 'C:\Program Files\Java\jdk-17'
docker version
powershell -NoProfile -ExecutionPolicy Bypass -File .\scripts\start-local.ps1
```

等待终端出现 `Started PetTravelApplication`，再打开 [Knife4j](http://127.0.0.1:18080/doc.html) 或 [Swagger UI](http://127.0.0.1:18080/swagger-ui/index.html)。[OpenAPI JSON](http://127.0.0.1:18080/v3/api-docs) 可用于导入 API 客户端。本项目的演示入口是后端接口文档。

启动脚本为 `pettravel-local` 创建 MySQL 8.4 和 Redis 7.4，分别绑定 `127.0.0.1:13318` 和 `127.0.0.1:16389`。空卷首次导入 MySQL 基础结构，应用启动时由 Flyway 执行版本迁移。脚本为本次进程产生 JWT 密钥，并设定本地测试数据库、关闭模型和使用本地 OSS 占位配置。应用端口冲突时，可在命令末尾加 `-Port 18081`，验收时使用相同端口。

## 查看核心功能

保留运行服务的窗口，在第二个 PowerShell 窗口进入仓库根目录。

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File .\scripts\smoke-local.ps1
```

脚本先核对应用的本次启动标记，再在演示库注册两个随机账号、为演示管理员设置角色、创建宠物和路线，并执行预约、取消、支付状态变更和完成操作。成功后，随机账号与演示 ID 存在已被 Git 忽略的 `.local/demo-login.json`。再次执行会创建新的演示数据。支付接口在此链路中更新订单状态，外部支付网关联调是独立验收项。

也可以在同一个窗口直接向应用发请求。

```powershell
$demo = Get-Content .\.local\demo-login.json -Raw | ConvertFrom-Json
$api = 'http://127.0.0.1:18080'
$login = Invoke-RestMethod -Method Post -Uri "$api/api/user/login" -ContentType 'application/json' -Body ($demo.user | ConvertTo-Json)
$headers = @{ Authorization = "Bearer $($login.data)" }
Invoke-RestMethod -Uri "$api/api/user/me" -Headers $headers
Invoke-RestMethod -Uri "$api/api/pets" -Headers $headers
Invoke-RestMethod -Uri "$api/api/route/hot" -Headers $headers
$body = @{ budget = 100; petId = $demo.petId; requirements = 'A short walk' } | ConvertTo-Json
Invoke-RestMethod -Method Post -Uri "$api/api/ai/routes/recommend" -Headers $headers -ContentType 'application/json' -Body $body
```

AI 本地推荐与工具推荐会返回 `RULE_FALLBACK/NOT_CONFIGURED`，知识问答返回 `NOT_CONFIGURED`。离线的模型和 RAG 验证通过 Maven 运行。真实服务的模型名、向量维度、密钥、调用上限和验收步骤见 [AI 评测与索引说明](ai-evaluation-and-index.md)。图片上传需要另行配置并验证真实 OSS。

## 停止与排查

在运行应用的窗口按 Ctrl+C。以下命令只停止本指南创建的 Compose 项目，演示数据卷保留供下次使用。

```powershell
docker compose --project-name pettravel-local -f compose.dev.yml ps
docker compose --project-name pettravel-local -f compose.dev.yml down
```

| 现象 | 检查方式 |
| --- | --- |
| Docker API 无法连接 | 启动 Docker Desktop，等 `docker version` 出现 Server 版本 |
| 依赖容器未就绪 | 执行 `docker compose --project-name pettravel-local -f compose.dev.yml ps` 检查健康状态。首次初始化比后续启动慢 |
| 应用端口冲突 | 使用 `-Port` 选择空闲端口。MySQL/Redis 固定使用本指南中的专用端口 |
| 请求返回 401 | 重新登录获取 JWT。每次脚本启动应用会重新生成 JWT 密钥 |
| 请求返回 403 | 确认操作要求普通用户还是管理员。账号角色与旧令牌的版本由数据库校验 |
| 只看见旧接口 | 在当前工作目录运行 `git branch --show-current`，再核对 /v3/api-docs |

维护已有业务数据库时，先读 [库存一致性说明](inventory-consistency-runbook.md) 与 [JWT 迁移说明](jwt-revocation.md)。演示用数据库基础结构只用于空库。
