# PET-AI-002 实施方案

基线 2081259，独立分支 codex/pet-ai-002-provider-integration，保留 JWT 依赖。只修改 AI 适配/配置、测试、手动冒烟脚本及文档；不升级依赖，不改库存和订单。

## 审查与设计

现有 ChatClient → OpenAiChatModel 链路真实有效；provider 仅支持 openai-compatible，base-url/model/path 可配置，密钥仅取 PETTRAVEL_AI_API_KEY 环境变量。重试已限制一次。SimpleClientHttpRequestFactory 的读取超时无法阻止持续分段返回的慢响应；缺少 401/429/5xx 经 HTTP 适配器至受保护接口的验证。目前没有可用密钥，不执行真实收费服务请求。

选用现有 Spring Framework 6.2.19 的 JdkClientHttpRequestFactory，配合 JDK 17 HttpClient；不增加依赖或自建后台任务池。该实现有覆盖响应头及响应体的取消计时器。新增 request-timeout 配置（默认10s，10ms..30s），实际 HTTP 总预算取它与旧 read-timeout 的较小值；connect-timeout 保留。禁止重定向，避免凭据转发。此预算针对模型 HTTP 交换，不包括数据库查询及应用排队。

另一方案是在线程池中等待 Future 超时；底层连接未必响应中断，容易遗留调用，故不采用。保留原 Simple 工厂只能提供读取间隔限制，不能满足本任务总时限要求。

模型网关保留 rank(String) 接口，改用 ChatResponse 读取可用 token 用量，日志只记录耗时、配置模型名和用量，绝不记录 Prompt、原始响应、密钥或异常正文。超时转换为现有 MODEL_TIMEOUT；401/429/5xx 沿用 MODEL_UNAVAILABLE，非法 JSON/ID 沿用 INVALID_RESPONSE。响应 API 不增加敏感元数据。

手动 PowerShell 冒烟脚本：无密钥明确跳过；有密钥先执行最小 Chat Completions 请求，再向本地受保护推荐接口发一次请求。JWT 也仅从环境变量取。预先给定隔离库候选快照以验证 ID/title/price；只输出状态、模型、耗时、token 计数，不打印原始请求或响应。自动化测试不调用收费 API。

来源：[Spring HTTP 实现](https://github.com/spring-projects/spring-framework/blob/v6.2.19/spring-web/src/main/java/org/springframework/http/client/JdkClientHttpRequest.java)、[Spring AI ChatClient](https://github.com/spring-projects/spring-ai/blob/v1.1.8/spring-ai-client-chat/src/main/java/org/springframework/ai/chat/client/ChatClient.java)。

## TDD 与验收

- [x] 新 worktree 全量129项基线通过，零失败/错误/跳过。
- [x] 新增本地 HTTP→ChatClient→Service→JWT接口测试10项：成功与数据库回填、401/429/500/503、非法JSON/ID、延迟响应头、慢分段响应、重定向。有效 RED 为4项断言失败，零执行错误。
- [x] 最小实现 HTTP 总预算及用量日志，51项 AI 测试定向 GREEN；原129项测试不修改断言。
- [x] 冒烟脚本与配置/本地启动说明；无密钥脚本 SKIPPED/退出0，未发请求，语法解析通过。
- [x] 独立代码评审与两项Minor修复复核完成；脚本UTF8问题先RED后GREEN，PS5.1/PS7各6个本机场景通过。
- [x] 最终clean test 139项通过，0失败/错误/跳过，真实容器4项实际执行；Surefire按classname#name比对原129项全部保留，新增10项。文档和原始证据已归档，保留独立分支，不推送或合并。
