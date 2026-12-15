# PET-AI-007 统一智能助手

## 目标与交付边界

用户在 `/travel/index.html#assistant` 登录后可以创建、重命名、删除及回看对话。统一消息入口处理通用问答、本人宠物档案、候选路线及场次、出行知识。界面保留单次推荐与问答。客户端只展示服务端返回的结构化场次和引用。取消、续问、重新生成均以持久化状态为准。

分支为 `codex/pet-ai-007-assistant`，基线 `84f5770`。Java 17、Spring Boot 3.5.16、Spring AI 1.1.8 沿用项目版本。开发与验收使用本机脚本、Mock 以及真实 MySQL/Redis。第三方凭据、账号或 API 调用统一留在外部依赖清单中。

## 数据库与历史恢复

```mermaid
erDiagram
    SYS_USER ||--o{ AI_ASSISTANT_CONVERSATION : owns
    AI_ASSISTANT_CONVERSATION ||--o{ AI_ASSISTANT_MESSAGE : contains
    AI_ASSISTANT_CONVERSATION {
        char id PK
        bigint user_id FK
        varchar title
        datetime updated_at
    }
    AI_ASSISTANT_MESSAGE {
        bigint id PK
        char conversation_id FK
        char request_key
        varchar speaker
        varchar status
        text content
        json details
        varchar error_code
        datetime lease_expires_at
    }
```

[V20261215.01](../src/main/resources/db/migration/V20261215.01__create_assistant_history.sql) 增加两个空表和外键。会话按用户及更新时间检索，当前最多展示最近 100 个。消息使用单调主键游标向前查询，响应按时间先后排列，默认 30 条，最多 50 条。JSON 中的消息 ID 和游标以十进制字符串传递。删除会话会级联删除其消息，进行中的会话须先停止或等待租约过期。

同一会话先锁定会话行，再读写消息。发送请求使用客户端生成的 UUID，数据库约束 `(conversation_id, request_key, speaker)`。首次提交在单个事务写入用户消息和助手占位。同键同内容重放原有结果，同键不同内容及另一条并发生成返回 409。模型联网和写 SSE 在事务提交之后执行。终态写回通过 `GENERATING` 条件更新，旧生成结果无法覆盖已经取消或已超时的消息。

`DATETIME(6)` 由 MySQL UTC 时钟写入。服务器异常退出时，45 秒数据库租约用于回收占位。历史在读到过期占位时显示失败，下一次写入时物化该状态。客户端刷新和应用重启均从 MySQL 恢复。

## 多轮上下文

```mermaid
flowchart LR
    A[前端带 JWT 发送消息] --> B[身份验证与会话行锁]
    B --> M[(MySQL 消息和生成状态)]
    B --> R[提交后运行只读业务分流]
    R --> T[现有宠物与路线工具]
    R --> K[现有 RAG 与 Java 引用校验]
    R --> H[读取前面已完成的用户与助手对]
    H --> W[按字节预算裁剪并生成话题摘录]
    W --> C[ChatMemory 和 MessageChatMemoryAdvisor]
    C --> D[ChatClient stream]
    T --> S[SSE 增量和结构化数据]
    K --> S
    D --> S
    S --> M
```

1. [AssistantHistory](../src/main/java/com/nfu/pettravel/ai/assistant/AssistantHistory.java) 按已验证的用户和会话 ID 查询最多 16 个已完成历史轮，当前、失败和取消轮不参与上下文。
2. [AssistantMemory](../src/main/java/com/nfu/pettravel/ai/assistant/AssistantMemory.java) 最多保留最近 8 个完整角色对，按 UTF-8 字节加消息开销控制 4,096 的保守输入预算，其中预留 1,024 给系统和协议。用户本轮限 2,400 字节。旧话题摘要采用用户消息片段提取，最多 220 字节。实际供应商 Token 分词仍按模型计费口径验证。
3. [AssistantChat](../src/main/java/com/nfu/pettravel/ai/assistant/AssistantChat.java) 通过 Spring AI Advisor 注入类型化历史及当前 `CONVERSATION_ID`。单轮 Chat Memory 只持有派生窗口，Advisor 的自动回写不落库。MySQL 保存用户消息与服务端确认的最终响应。 [Spring AI 1.1 Chat Memory](https://docs.spring.io/spring-ai/reference/1.1/api/chat-memory.html)
4. [AssistantSkills](../src/main/java/com/nfu/pettravel/ai/assistant/AssistantSkills.java) 优先识别明确的路线、宠物和知识请求。场次支持明确日期及今天、明天、后天，预算或宠物不足时请求澄清。Java 先按可信用户查询宠物，再委托既有 Tool Calling 校验候选和路线场次组合。RAG 使用原有片段白名单，与历史调用相同。通用模型输出由安全 Markdown 渲染器展示，业务卡片来源独立。

## SSE 协议与资源

```mermaid
sequenceDiagram
    participant U as 已登录浏览器
    participant S as Spring MVC SseEmitter
    participant DB as MySQL
    participant A as ChatClient 或只读服务
    U->>S: POST stream，携带请求 UUID
    S->>DB: 校验归属并持久化本轮占位
    S-->>U: started
    S->>A: 请求生成或查询
    A-->>S: 分片或已验证业务结果
    S-->>U: delta、tool 或心跳
    alt 生成成功
        S->>DB: 条件写回 COMPLETED
        S-->>U: routes、citation、done
    else 用户停止、网络断开或超时
        S->>A: 取消订阅或打断等待
        S->>DB: 条件写回 CANCELLED / FAILED
        S-->>U: error、done（仍连接时）
    end
```

| 方法与地址 | 能力 |
| --- | --- |
| GET /api/ai/assistant/conversations | 查看本人最近会话 |
| POST /api/ai/assistant/conversations | 新建，提交 `title` |
| PATCH /api/ai/assistant/conversations/{id} | 更名，提交 `title` |
| DELETE /api/ai/assistant/conversations/{id} | 删除无活跃生成的本人会话 |
| GET /api/ai/assistant/conversations/{id}/messages | `before` + `size` 历史消息游标 |
| POST /api/ai/assistant/conversations/{id}/stream | 提交 `requestId` 和 `message`，连接接受后返回 SSE |
| POST /api/ai/assistant/conversations/{id}/requests/{requestId}/stop | 停止本人指定消息生成 |

SSE 支持 `started`、`delta`、`tool`、`citation`、`routes`、`error` 和 `done`。心跳为注释，每 2 秒发送，便于 Servlet 在无模型分片时发现断线。流式接口复用 JWT 拦截器，在异步交接时清理请求线程身份，后台通过显式用户 ID 访问数据库。

[AssistantStream](../src/main/java/com/nfu/pettravel/ai/assistant/AssistantStream.java) 同时运行最多四个会话，使用有界分片预取，作用域内维护连接及任务句柄。Stop 接口与断线或超时共享终态更新。取消或失败可以记录已接受的部分文本，后续上下文只读成功轮。浏览器用 fetch 传递 Bearer，请求未收到 `done` 时显示连接中断。重新生成使用新 UUID，历史旧回答仍可查看。

本机慢速协议复现了取消订阅后 JDK WebClient 缓存继续读取响应的问题。助手流式 ChatModel 使用 Spring Boot 管理版本的 Reactor Netty HTTP 客户端和独立的四连接池。Spring 在关闭应用时管理该池和事件循环。同步模型调用仍使用已有的 JDK 请求工厂。实际浏览器和协议演练共触发三个慢速请求，两次用户停止及一次网络断开后，脚本上游均观察到连接关闭。 [WebClient HTTP 客户端与资源生命周期](https://docs.spring.io/spring-framework/reference/6.2/web/webflux-webclient/client-builder.html)

## 可重复执行的本机验收

```powershell
.\mvnw.cmd -o -B -ntp clean test
node --test scripts/assistant-web.test.mjs scripts/ai-acceptance-proxy.test.mjs
.\mvnw.cmd -o -B -ntp -DskipTests compile jar:jar spring-boot:repackage
New-Item -ItemType Directory -Force .local/assistant-verification | Out-Null
$playwright = 'C:\tools\playwright\package'
pwsh -File scripts/rehearse-assistant-browser.ps1 -Jar target/pettravel-0.0.1-SNAPSHOT.jar -EvidenceDirectory .local/assistant-verification -BrowserRuntime $playwright
```

浏览器演练使用 PowerShell 7.4+、Java 17、Node.js 22+、已安装的 Chrome 和本机 Playwright。脚本仅使用已有的 `mysql:8.4` 和 `redis:7.4-alpine` 镜像，并自动清理本次容器。模型端由回环脚本模拟分片、工具调用和 1,024 维向量。测试账号及路线为独立合成数据。

| 阶段 | 实现与 RED → GREEN 记录 | 本地提交 |
| --- | --- | --- |
| A | 缺少会话表的迁移断言失败。迁移、用户归属、游标、并发幂等和租约通过 3 项真实 MySQL 验证。 | `b422d81` |
| B | 上下文窗口与 Advisor 阶段先验证缺失实现，再通过 5 项 Java 测试，其中 3 项使用真实 MySQL。 | `eac995e` |
| C | 反证缺少 Servlet SSE。发送、停止、超时与错误脱敏通过，阶段共 6 项相关测试。 | `feb6c47` |
| D | 缺少预算澄清时错误落入普通对话。修复后业务分流、工具、引用和旧 AI 回归共通过 76 项。 | `c16fe8f` |
| E | 前端协议模块缺失导致 RED。通过 3 项分片解码、断线和安全 URL 测试，并开始浏览器演练。 | `d3cbd90` |

Chrome 桌面和 390 像素移动视口核对了登录、追问、会话隔离、刷新保留引用和路线、重命名、删除、停止及重新生成。移动视口还验证了网络断开时禁用发送、恢复联网后清除离线提示。安全检查覆盖外部宠物拒绝、异常场次 ID 降级和 Markdown 原始 HTML 作为文本呈现。演练前后 MySQL 订单仍为 0，MySQL 与 Redis 的场次库存均为 3。浏览器内置桥接不可用，使用已安装 Chrome 和本地 Playwright 取得 `assistant-desktop.png`、`assistant-mobile.png` 与 `browser.log`。独立应用重启后，`restart.log` 确认历史文本、引用与取消终态可恢复。

PET-AI-006 的 JVM 转储显示 Spring 正在等待 Hikari 池退出，部分容器测试上下文在测试结束后仍保留。现有真实容器测试类按 Spring 测试生命周期标记独立关闭，保留原有调度与库存断言。初次验证中主动关闭上下文触发了 Spring 测试监听器错误，已经移除手动关闭代码。另一次运行同时写入 Maven 输出目录，装配异常的结果未计入验收。

最终 Java 17 全量通过 **366 项**，失败、错误和跳过均为 0。按类名和方法名对照 Surefire XML，基线 353 项全部执行。原有 99 项 MySQL/Redis 集成测试与 11 项真实 MySQL 迁移测试继续实际运行，加上 3 项真实 MySQL 会话测试，容器测试合计 113 项。最终运行未再出现 Surefire 子 JVM 强制回收。Node.js 测试共 11 项通过，含 8 项 PET-AI-006 评测器回归。日志为 `F-accepted-full.log`、`F-verification.txt` 和 `F-node.log`。

### 主要修改清单

| 范围 | 文件 |
| --- | --- |
| 会话领域及接口 | [迁移脚本](../src/main/resources/db/migration/V20261215.01__create_assistant_history.sql)、[持久层](../src/main/java/com/nfu/pettravel/ai/assistant/AssistantHistory.java)、[HTTP 接口](../src/main/java/com/nfu/pettravel/ai/assistant/AssistantController.java) |
| 上下文与资源 | [AssistantMemory](../src/main/java/com/nfu/pettravel/ai/assistant/AssistantMemory.java)、[AssistantChat](../src/main/java/com/nfu/pettravel/ai/assistant/AssistantChat.java)、[模型配置](../src/main/java/com/nfu/pettravel/ai/AiModelConfiguration.java)、[AssistantStream](../src/main/java/com/nfu/pettravel/ai/assistant/AssistantStream.java) |
| 业务只读与验证 | [AssistantSkills](../src/main/java/com/nfu/pettravel/ai/assistant/AssistantSkills.java)、[工具适配](../src/main/java/com/nfu/pettravel/ai/AiToolRecommendationService.java)、[知识服务](../src/main/java/com/nfu/pettravel/ai/knowledge/KnowledgeService.java) |
| 页面与协议 | [对话界面](../src/main/resources/static/travel/assistant.js)、[SSE 解码](../src/main/resources/static/travel/assistant-protocol.js)、[响应式样式](../src/main/resources/static/travel/assistant.css) |
| 自动验证 | [MySQL 会话测试](../src/test/java/com/nfu/pettravel/ai/assistant/AssistantMysqlTest.java)、[MVC SSE 测试](../src/test/java/com/nfu/pettravel/ai/assistant/AssistantStreamTest.java)、[浏览器脚本](../scripts/assistant-browser.cjs) |

## 遗留与外部依赖

- 厂商真实流式协议、工具选择、中文语义召回、限流和费用待取得厂商账号、API Key 及授权后另行验收。
- 本轮按现有单应用进程验证流式停止和浏览器断线。数据库保持多实例终态幂等，跨实例停止时的立即连接中断未验证。
- 业务分流支持指定意图及已列明的日期、预算和宠物表达。超出已识别表达的情况可能需要用户补充。
- 摘要为有界历史上的原文摘录。长期会话的全历史摘要和外部持久化向量设施未纳入本阶段。

## AI 应用开发复习题

1. 为什么聊天记录和 Chat Memory 应该有不同职责？
2. MySQL 如何保证同一会话最多只有一条活跃生成？
3. 幂等请求标识相同但正文不同，为什么返回 409？
4. 为什么外部模型调用应该在会话事务提交后执行？
5. 如何在模型异常后确保重试不覆盖旧回答？
6. Chat Memory 的 Conversation ID 为什么不能由模型决定？
7. 带 UTF-8 预算的裁剪如何处理中文和 Emoji？
8. 为什么失败及取消内容不应进入后续对话上下文？
9. 如何用 Servlet SSE 支持断线检测和心跳？
10. 为什么浏览器在需要 Bearer Header 时可用 fetch 读取 SSE？
11. 停止生成涉及哪些模型、线程和数据库状态？
12. 为什么 RAG 来源需要校验到本轮召回的片段？
13. 为什么推荐服务要校验路线 ID 和场次 ID 的组合？
14. 如何屏蔽 Markdown 中的脚本标签及危险 URL？
15. 怎样区分 Mock 协议测试和真实厂商验收？
