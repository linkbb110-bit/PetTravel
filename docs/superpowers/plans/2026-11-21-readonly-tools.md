# PET-AI-003 设计与 TDD 计划

基线1dd25e6，独立分支codex/pet-ai-003-readonly-tools。保留原推荐接口和响应；新增POST /api/ai/routes/recommend/tools，复用原DTO、归属查询、候选查询、白名单及降级。无需数据库迁移或依赖升级。

## 方案

- 采用Spring AI 1.1.8 @Tool + ToolCallbacks + ChatClient + DefaultToolCallingManager，内部自动执行关闭。Java显式处理模型返回的tool_calls并把框架生成的工具结果加入下一轮。自动内部循环不易统一限制轮数和总预算，因此不采用；不引入Agent。
- 每次请求注册getMyPetInfo(petId字符串)与searchAvailableRoutes(budget十进制字符串)，不全局注册，不注册SQL/订单/库存工具。工具严格拒绝多余字段、非法类型/范围、重复JSON字段；模型没有userId参数。
- JWT线程只捕获已验证userId。服务端会话通过ToolContext传递身份、请求petId/预算、截止时间、调用计数和已返回路线集合；模型不能构造此对象。工具重复查询本人且本请求指定宠物，仅返回品种/月龄/疫苗/自报标签。
- 提取原Service的只读查询与输出校验为可复用方法；工具只用这些方法/Mapper。原接口控制流程不变。路线候选最多20条，模型最终ID必须属于本次工具实际返回的集合，标题价格由Java记录回填。无工具或未查询路线时明确规则降级，不把猜测算作工具成功。
- 最多3次模型请求、4次工具调用、每轮最多4个调用；参数最多2048字符，最终结果最多3条。预算不能超过用户请求，候选以初始20条为上界，工具查询可进一步收窄。
- 请求使用4线程、无排队的受控执行器；从JWT主线程显式传入身份，拒绝ThreadLocal继承。调用线程按request-timeout等待，超时关闭会话并取消Future；JDK HTTP支持中断取消，每次HTTP预算不超过剩余时间。读查询启用2秒事务查询超时；无法中断的驱动仍最多占用4个工作线程，会话关闭后不得继续调用模型/工具。超时前没有准备好可验证降级候选则返回受控503（AI_UNAVAILABLE），不伪称空候选。
- 缺配置沿用NOT_CONFIGURED；模型/工具错误与限制触发沿用MODEL_UNAVAILABLE，超时MODEL_TIMEOUT，非法最终ID/格式INVALID_RESPONSE。工具异常正文不回传模型或客户端，不记录Prompt/参数/响应/密钥。

## 验证

- [x] 独立worktree139项基线通过，Docker真实4项执行。
- [x] 新接口26项RED中25项断言失败、0执行错误，覆盖正常、无工具、归属/注入、非法ID/预算、未知工具、无候选、超时/异常、次数/轮数、未知最终ID、跨线程身份。
- [x] 最小实现→GREEN，首次全部82项AI通过；新增本机OpenAI HTTP协议tool_calls→tool results→final，不调用收费API。
- [x] 独立评审1 Important/1 Minor分别先RED后修复复核，33项新增测试全部GREEN，保留原测试断言。
- [x] 独立代码评审修复复核；最终clean test共172项通过，0失败/错误/跳过，真实容器4项执行；按classname#name确认原139项全部保留，新增33项。
- [x] 文档交付：文件清单、时序、身份隔离、初学者说明、真实提供商联调计划。真实Key缺失，未执行真实模型工具调用；保留独立分支，不推送或合并。

来源：[Spring AI tools](https://docs.spring.io/spring-ai/reference/1.1/api/tools.html)、[v1.1.8 ToolCallingManager](https://github.com/spring-projects/spring-ai/blob/v1.1.8/spring-ai-model/src/main/java/org/springframework/ai/model/tool/DefaultToolCallingManager.java)。无有效Key时仅声称框架/Mock协议通过。
