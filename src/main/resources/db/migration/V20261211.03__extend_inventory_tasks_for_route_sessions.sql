-- NULL denotes a route-level task. A session task can be recorded before its order exists.
ALTER TABLE inventory_compensation_task
    ADD COLUMN session_id BIGINT NULL,
    ADD KEY idx_inventory_task_session_retry (session_id, task_status, next_retry_time),
    ADD KEY idx_inventory_task_route_session_status (route_id, session_id, task_status);
