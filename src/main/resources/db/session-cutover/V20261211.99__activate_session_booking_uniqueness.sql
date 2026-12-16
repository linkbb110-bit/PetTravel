-- 仅由切换环境显式加载。停掉旧写入进程并验证两套新索引后执行。
ALTER TABLE appointment_order DROP INDEX uk_order_user_route_active;
