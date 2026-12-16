# V1.0 本地部署

## 启动及停止

Linux 容器引擎、JDK 17、PowerShell 7 和现有 Maven 缓存可复用。以独立开发检出为当前目录执行。

```powershell
.\scripts\start-v1.ps1 -Seed
.\scripts\start-v1.ps1 -Stop
```

可通过 `-Project pettravel-v1-lab -Port 18120` 建立另一套数据隔离的演示。模拟收银台占用宿主机回环端口 18089，同一时间运行一套演示。端口及初始管理员从每个项目的 `.local/<项目名>.env` 读取。首次启动会生成随机凭据，新环境自定义字段见 `deploy/demo.env.example`。复用已有数据时保留原来的安全配置，JWT 密钥轮换会影响现有会话和签到凭证。脚本通过 Flyway 自动初始化空库。

使用 [GitHub Releases](https://github.com/linkbb110-bit/PetTravel/releases) 提供的可执行 JAR 时，将下载文件放入检出目录的 target，并保存为 pettravel-0.0.1-SNAPSHOT.jar，再执行启动命令。Release 的 SHA-256 用于校验下载内容。

应用、MySQL、Redis、Qdrant、模拟渠道各有健康检查。数据库及向量服务使用 Compose 内部网络。模拟器在应用的网络命名空间内使用回环地址处理交易接口和签名回调，浏览器访问单独的收银台入口。页面由 Spring Boot 提供。 [Docker Compose 启动依赖及健康检查](https://docs.docker.com/compose/how-tos/startup-order/)

```powershell
docker compose --env-file .local/pettravel-v1.env -f compose.v1.yml ps
docker compose --env-file .local/pettravel-v1.env -f compose.v1.yml logs --tail 100 app simulator
Invoke-RestMethod http://127.0.0.1:18080/internal/ready
```

默认只在宿主机回环地址发布应用和模拟收银台。启用知识管理时使用本地确定性向量。浏览器验收脚本只读取指定的本机演示配置。

## 备份与恢复

1. 备份前暂停演示入口和任务写入，使用 `docker compose … stop simulator app` 保持同一数据截点。检查现场没有进行中的确认、退款及索引操作。
2. MySQL 使用数据库内的 `mysqldump --single-transaction --no-tablespaces` 导出业务库。通过容器内的环境变量提供密码，备份文件及密钥配置留在受控目录。Compose 中的卷分别保存 MySQL、Redis、Qdrant、资质及知识文件和模拟网关账本；用只读挂载归档卷。卷名称以实际 Compose 项目名为前缀。
3. 对备份生成 SHA-256 清单，保留应用 Git 标签、数据库迁移版本和镜像标识。应用版本变更前保留旧 JAR 及对应配置。历史订单、交易记录和支付模拟器状态应属于同一备份批次。
4. 恢复到新项目和全新卷。先恢复 MySQL、Redis 和文件，恢复 Qdrant 或按 MySQL 中发布的文档版本重建索引，再启动应用执行 Flyway。保留原部署以便回退。
5. 用健康检查、已有账号登录、本人订单与支付退款详情、场次余量、知识检索和已保存资料证实新环境正常。核对 Redis 与 MySQL 库存及模拟交易账本。完成业务复验后再切换用户入口。

数据库导出示例，PowerShell 7.4+ 对原生命令重定向使用字节流。

```powershell
docker compose --env-file .local/pettravel-v1.env -f compose.v1.yml exec -T mysql sh -c 'MYSQL_PWD="$MYSQL_PASSWORD" mysqldump --single-transaction --no-tablespaces -u "$MYSQL_USER" "$MYSQL_DATABASE"' > D:\DevArtifacts\PetTravel\V1.0\pettravel-v1.sql
```

演示环境用于本机体验。对外部署前单独验收真实服务、TLS 入口、数据库加密与备份保管策略、凭据轮换、留存和监控告警。
