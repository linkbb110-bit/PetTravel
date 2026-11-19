# JWT 动态权限撤销（PET-S1-002）

## 判定规则

HTTP /api/** 受保护接口、管理员 WebSocket 握手与每次通知发送共用 TokenAuthenticationService。验签/到期校验后直接查询 MySQL 当前账号状态、角色、auth_version，不使用 Redis 缓存角色。JWT 中的 role 保留给旧客户端，授权只采用数据库当前角色。

| 情况 | HTTP / WebSocket 握手 |
|---|---|
| 无效、过期、缺少用户/到期声明、非法数字声明、用户不存在/已删除、版本不匹配 | 401 |
| 账号禁用 | 403（优先于版本不匹配） |
| 数据库访问异常，无法验证身份 | 503；拒绝访问 |
| 当前数据库角色不是 ADMIN，访问管理员功能 | 403；若版本已失效先返回 401 |

旧 Token **缺少** auth_version 时按 0 校验，只有数据库版本仍为 0 才有效。新登录签入数据库当前版本。客户端遇到 401 应重新登录，不使用旧角色快照重试管理员请求。

已升级的 WS 无法再返回 HTTP 状态：权限/到期/版本拒绝用 1008 关闭，数据库验证不可用用 1011 关闭。服务器会先停止发送并移除会话。复核发生在握手和每次发送前；没有通知时闲置连接不保证立即断线，但不能再接收受保护通知。应用不向 WS attributes 复制原始 JWT；Spring WebSocket 的握手请求头仍可能保留 Authorization 或子协议凭据，禁止记录完整请求头或会话。

## 数据库与受控操作

增量迁移 V20261119.02__add_user_auth_version.sql：sys_user.auth_version BIGINT NOT NULL DEFAULT 0。历史迁移及 MySQL 初始结构不改写。为避开原工作区已有的 V20261119.01 收藏功能迁移，本任务使用 .02；Flyway 允许版本号间隔，本功能不依赖收藏表。独立功能分支共八个迁移；若组合分支包含收藏则为九个。测试明确要求七个基线版本及 .02 各出现一次、顺序正确，并核对生产目录发现数与数据库成功应用数一致，不把另一任务文件作为隐式依赖。

当前仓库没有禁用、改角色、改密码 HTTP 入口。本次仅为后续业务路径提供受控 Service 方法，**没有新增 Controller**：

- SysUserService.changePassword(currentPassword, newPassword)：从 UserContext 取得本人，校验当前 BCrypt 密码，使用旧哈希 CAS 更新密码并将版本加一。新密码至少 8 字符且最多 72 个 UTF-8 字节，符合 BCrypt 输入界限；不允许通过参数指定他人。
- changeUserRole(userId, role) / setUserEnabled(userId, enabled)：沿用 @AdminOnly，并重读操作者当前数据库状态/角色；只有真实状态变化才原子递增版本。返回 false 表示没有匹配状态变更（包含目标不存在或已删除）。
- 旧明文密码升级路径同样原子递增版本。重新启用不会降低版本，也不会让先前 Token 重新生效。

所有敏感字段和 auth_version=auth_version+1 在同一条 SQL 内变更，不在 Java 中先读再覆盖版本。改密码的旧哈希 CAS 保证相同旧密码快照的并发写只有一个成功。版本为有符号 BIGINT，溢出应使更新失败，不允许重置或回绕。

authVersion 字段禁止通用 ORM 更新自动写入，避免只修改手机号等普通字段时，把默认值或陈旧版本覆盖到数据库。版本只由上述显式 SQL 递增。显式 null 的 auth_version 声明在 JJWT 归一化前拒绝；仅真正缺失字段兼容版本 0。

**调用约束：** 管理操作必须通过 Spring 注入的 Service 代理执行，调用线程具有经过验证的 UserContext。不要通过通用 IService.updateById、BaseMapper 或外部 SQL 绕过这些方法修改密码/角色/状态。必要的运维 SQL 必须在同一语句中递增版本。本实现不安装数据库触发器，不能自动截获仓库外的写入。

## 发布与风险

1. 先在数据库副本验证新增列及本次发布包含的全部 Flyway 版本，再按发布流程迁移；本开发任务不会连接正式库。
2. 全部服务实例升级后再启用撤销操作。滚动发布期间旧实例仍会信任 JWT 快照，不能提供统一撤销保证；不应将降级回旧代码当作安全回滚。
3. HTTP 每次身份验证增加一次数据库读取，WS 每次发送也读取当前身份。数据库故障不放行，没有缓存降级；需监控查询延迟、连接池和 503。
4. 权限变更提交后后续验证生效；已经通过验证并执行中的事务不被追溯取消。预约、库存、订单事务、Lua 和补偿逻辑保持独立。

## 验证

~~~powershell
.\mvnw.cmd -Dtest=DynamicAuthorizationTest,UserRevocationPersistenceTest test
.\mvnw.cmd -Dtest=ExternalRedisMysqlInventoryIntegrationTest test
.\mvnw.cmd clean test
~~~

使用隔离 H2 和 Testcontainers MySQL/Redis，不连接业务数据库。Docker 验收必须检查真实集成类 4 项全部实际执行、零跳过；迁移测试同时覆盖新列默认值及真实 MySQL 的版本递增 SQL。
