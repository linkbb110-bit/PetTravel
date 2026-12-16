# JWT Revocation Implementation Plan

> **For agentic workers:** Use superpowers:executing-plans with TDD; request one independent review after implementation.

**Goal:** PET-S1-002 动态撤权，HTTP 与 WS 使用相同数据库权威身份。
**Architecture:** 共享认证服务；原子用户敏感写入；Flyway 添加版本；推送前复核。
**Tech Stack:** Java 17, Boot 3.2.4, MyBatis-Plus 3.5.6, JJWT 0.12.6。
**Spec:** docs/superpowers/specs/2026-11-19-jwt-revocation-design.md

## Global Constraints
不升级依赖、不修改库存/预约/订单事务、不修改业务数据库、不加 HTTP 接口；交付于 codex/pet-s1-002-jwt-revocation-isolated 独立 worktree，不合并/推送 main。
沿用 PET-S1-001 同提交已通过的 53 项 clean 基线；不重复未变更基线测试。

## Review Focus
- 旧 token 缺失版本只映射 0；负数、字符串、浮点数、溢出均拒绝。
- 禁用优先 403；版本错误 401；DB 503 不混入 token 401，不留下线程身份。
- 当前 DB 角色而非 JWT role 决定管理员访问；不存在或已删除用户不能放行。
- 密码并发变更使用旧哈希 CAS；状态/角色重复设置不无意义撤销；敏感 SQL 原子加版本。
- 已连接 WS 不存原始 JWT，发送前校验过期、角色、禁用、版本及 DB 可用性。

## Task 1: Shared authentication
Files: TokenAuthenticationService; JwtTokenInterceptor; WS handshake/handler; JwtUtils; SysUser entity; ErrorCode; migration/H2 schema.
Interface: authenticate(String token) -> AuthenticatedUser(id, role, version, expiresAt); validateCurrentUser(id, version, expiresAt) -> same identity.
- [x] RED: HTTP/WS 黑盒行为测试与新签发默认版本、精确迁移清单失败；运行并保存真实断言失败。
- [x] GREEN: 实现共同判定与迁移、HTTP/WS 接入；适配原 WS 测试的数据库依赖，保留原断言。
- [x] GREEN check: targeted authentication/migration tests pass.

## Task 2: Sensitive writes and database proof
Files: SysUserService/Impl, SysUserMapper/XML, user security integration tests, existing real MySQL test.
Interfaces: changePassword(currentPassword,newPassword) uses current UserContext; changeUserRole(id,role), setUserEnabled(id,boolean) require ADMIN.
- [x] RED: SQL 层版本递增、变更后旧 token 拒绝、新登录版本、无权限修改及 CAS；真实 MySQL auth_version 默认/递增及迁移完整性断言（基线七个加本任务 .02，不依赖收藏文件）。
- [x] GREEN: 原子窄 SQL 与 Service 校验，旧密码升级加版本；不增加 Controller。
- [x] GREEN check: targeted tests including real MySQL/Redis pass.

## Task 3: Refactor, regression, review
- [x] 合并重复认证与失败响应代码，保留密码/版本并发语义，更新 README 和运行说明。
- [x] .\mvnw.cmd clean test，核对 53 项原有测试和新增测试均无失败/错误/跳过。
- [x] 独立评审；任何重要修复先加 RED 再 GREEN。
- [x] git diff 核对受保护业务文件未变，记录结果与风险。留在 feature 分支供审查，不合并 main。
