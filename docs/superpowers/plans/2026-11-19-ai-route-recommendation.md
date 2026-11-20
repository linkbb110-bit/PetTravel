# PET-AI-001 设计与实施计划

基于 dd0df7b（JWT 88项基线），分支 codex/pet-ai-001-route-recommendation。只从提交建立 worktree，禁止带入收藏或原目录暂存文件。

## 兼容评估与理由
- Boot 3.5.16 + AI 1.1.8，Java17。先仅改Boot版本，88项全通过（包括真实MySQL/Redis）。保留MP3.5.6和Flyway10.20.1。
- 新增OpenAPI兼容测试证实旧Springdoc的ControllerAdviceBean(Object)错误；局部换Springdoc2.8.15 MVC starter，保留Knife4j4.1.0并排除其旧Springdoc/Swagger依赖。
- 使用Spring AI BOM管理spring-ai-openai、spring-ai-client-chat稳定库；手工创建ChatModel/ChatClient，缺少Key不会使整个应用启动失败。AI2.x需要Boot4，不在本任务范围。
- 无数据库迁移，不改库存Lua/预约/订单事务及补偿协议。

## 请求与调用
POST /api/ai/routes/recommend，JWT动态鉴权沿用基线。
request: budget(BigDecimal，0..1000000，最多2位小数)、petId(正Long)、requirements(非空，最多1000字符)。
先以userId+petId+is_deleted=0查询本人宠物；缺失/他人统一404，不向模型泄露他人资料。现有疫苗资格不满足则400。
只读查询上线、未删除、余量>0、价格>=0且<=预算路线，按价格/id排序、最多20条候选。
向模型发送必要旅行特征：品种、月龄、疫苗、自报性格标签，以及预算/需求和候选id/title/price。排除主人/宠物ID、名字、头像、密码、手机等字段。数据为不可信JSON，使用Prompt消息直接传入，避免模板解释。
模型只返回 JSON {"routeIds":["..."]}，最多3条。Java拒绝集合外ID、重复ID、空数组、额外字段、数字ID、坏JSON和过长响应；使用DB快照回填标题价格，不回传模型自由文本，避免虚构地理/日期/适宠能力/库存。

## 失败与模型
mode=MODEL / RULE_FALLBACK / NO_CANDIDATES。fallbackReason=NOT_CONFIGURED / MODEL_TIMEOUT / MODEL_UNAVAILABLE / INVALID_RESPONSE。
规则降级仅用当前候选前3条，不声称满足未建模的条件。
OpenAI-compatible提供商、base URL、model、连接/读取超时由配置控制；Key只读PETTRAVEL_AI_API_KEY环境变量。默认AI关闭、model空；自动化测试始终Mock ChatModel或本地HTTP服务器，禁止收费API。
单次尝试，无工具调用，无SQL或库存写入；连接/读取超时受限。无RAG、向量库或Agent。接口只提供路线候选，不承诺日期、场次或可预约性。

## TDD步骤
- [x] 兼容门槛：原88项全通过；新增接口合约RED：10项中9项断言失败、无编译错误。
- [x] 新增Mock ChatModel的正常排序/超时/非法响应/归属测试并记录RED（14项断言失败，无错误）。
- [x] 实现DTO、Controller、只读Service、Spring AI适配与配置；初次定向24项GREEN。
- [x] 本地HTTP协议与超时测试及边界增至33项GREEN；独立评审发现开关与小数petId问题，8项回归RED中5项断言失败，最小修复后41项全部GREEN，复核无未决发现。
- [x] 全量clean test：129项通过、0失败/错误/跳过，真实MySQL/Redis4项实际执行；按classname#name确认原88项全部保留。独立评审修复复核完成，文档及原始日志归档，分支保持隔离。

来源：
https://github.com/spring-projects/spring-ai （1.1.x ↔ Boot3.5.x）
https://docs.spring.io/spring-boot/3.5/system-requirements.html
https://spring.io/blog/2026/06/12/spring-ai-1-1-8-1-0-9-avaialble-now/
https://springdoc.org/v2/ （Boot3.5对应2.8.x到2.10.x）
https://docs.spring.io/spring-ai/reference/1.1/api/chatclient.html
