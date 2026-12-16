# PetTravel · 携宠出行预约与运营平台

PetTravel 提供场次级预约、交易售后、运营工作台和带知识引用的智能出行助手。用户明确确认后，Agent 通过同一套预约服务落单。

Java 17 · Spring Boot 3.5 · MySQL 8.4 · Redis 7.4 · Qdrant 1.16

## 产品截图

截图来自 V1.0 隔离演示环境。运营金额来自演示账本，移动端展示待确认的 Agent 提案。

<img src="docs/screenshots/v1-desktop-operations.png" alt="PetTravel 桌面运营工作台" width="720">

<img src="docs/screenshots/v1-mobile-agent.png" alt="PetTravel 移动端待确认的出行提案" width="300">

## 本地演示

在当前检出根目录准备 Java 17、Docker Linux Engine 和 PowerShell。自动部署会启动 Spring Boot、MySQL、Redis、Qdrant 和本地模拟支付渠道。

```powershell
.\scripts\start-v1.ps1 -Seed
```

打开 [PetTravel](http://127.0.0.1:18080/travel/index.html)。普通用户从网页注册；演示管理员的凭据由脚本生成并保存在 `.local/pettravel-v1.env`。使用 `.\scripts\start-v1.ps1 -Stop` 停止演示服务。现有 JAR 会直接复用。

- [V1.0 交付、架构图、ER 图与源码阅读路线](docs/v1-delivery.md)
- [部署、备份与恢复](docs/v1-deployment.md)
- [用户及管理员操作](docs/v1-manual.md)
- [Agent 安全设计](docs/pet-ai-009-agent.md)
- [开发与贡献](CONTRIBUTING.md)

## 验证

```powershell
.\mvnw.cmd clean verify
python scripts/verify-surefire.py
node --test scripts/agent-web.test.mjs scripts/assistant-web.test.mjs scripts/knowledge-web.test.mjs scripts/ai-acceptance-proxy.test.mjs
```

V1.0 本地验收通过 399 项 Java 测试，含 133 项真实容器测试，失败、错误和跳过均为 0。前端与评测脚本通过 15 项。

Maven 回归使用隔离容器。Compose 演示使用本地确定性 Embedding 与模拟支付。真实模型、真实支付渠道及外部 OSS 属于独立的外部验收事项。
