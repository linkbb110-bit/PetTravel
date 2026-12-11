DROP TABLE IF EXISTS inventory_compensation_task;
DROP TABLE IF EXISTS appointment_order;
DROP TABLE IF EXISTS route_session;
DROP TABLE IF EXISTS pet_info;
DROP TABLE IF EXISTS camp_route;
DROP TABLE IF EXISTS sys_user;

CREATE TABLE camp_route (
    id BIGINT PRIMARY KEY,
    title VARCHAR(100) NOT NULL,
    price DECIMAL(10, 2) NOT NULL,
    total_stock INT NOT NULL,
    available_stock INT NOT NULL,
    version INT NOT NULL DEFAULT 0,
    status INT NOT NULL,
    create_time TIMESTAMP NOT NULL,
    update_time TIMESTAMP NOT NULL,
    is_deleted INT NOT NULL DEFAULT 0,
    CHECK (available_stock >= 0),
    CHECK (available_stock <= total_stock)
);

CREATE TABLE route_session (
    id BIGINT PRIMARY KEY,
    route_id BIGINT NOT NULL,
    starts_at TIMESTAMP(0) NOT NULL,
    ends_at TIMESTAMP(0) NOT NULL,
    booking_deadline_at TIMESTAMP(0) NOT NULL,
    price DECIMAL(10, 2) NOT NULL,
    total_stock INT NOT NULL,
    available_stock INT NOT NULL,
    status TINYINT NOT NULL DEFAULT 0,
    inventory_ready TINYINT NOT NULL DEFAULT 0,
    version BIGINT NOT NULL DEFAULT 0,
    create_time TIMESTAMP(0) NOT NULL,
    update_time TIMESTAMP(0) NOT NULL,
    CONSTRAINT uk_session_id_route UNIQUE(id, route_id),
    CONSTRAINT fk_session_route FOREIGN KEY (route_id) REFERENCES camp_route (id),
    CHECK (booking_deadline_at <= starts_at AND starts_at < ends_at),
    CHECK (price >= 0),
    CHECK (available_stock >= 0 AND available_stock <= total_stock),
    CHECK (status IN (0, 1, 2, 3, 4)),
    CHECK (inventory_ready IN (0, 1))
);
CREATE INDEX idx_session_route_status_start ON route_session(route_id, status, starts_at, id);
CREATE INDEX idx_session_status_end ON route_session(status, ends_at, id);

CREATE TABLE pet_info (
    id BIGINT PRIMARY KEY,
    user_id BIGINT NOT NULL,
    name VARCHAR(50) NOT NULL,
    breed VARCHAR(50) NOT NULL,
    age INT NOT NULL,
    avatar_url VARCHAR(500),
    vaccine_status INT NOT NULL,
    character_tags VARCHAR(1000),
    create_time TIMESTAMP NOT NULL,
    update_time TIMESTAMP NOT NULL,
    is_deleted INT NOT NULL DEFAULT 0
);

CREATE TABLE appointment_order (
    id BIGINT PRIMARY KEY,
    user_id BIGINT NOT NULL,
    pet_id BIGINT NOT NULL,
    route_id BIGINT NOT NULL,
    order_status INT NOT NULL,
    pay_time TIMESTAMP,
    create_time TIMESTAMP NOT NULL,
    update_time TIMESTAMP NOT NULL,
    is_deleted INT NOT NULL DEFAULT 0,
    session_id BIGINT,
    order_amount DECIMAL(10, 2),
    currency CHAR(3),
    session_starts_at TIMESTAMP(0),
    session_ends_at TIMESTAMP(0),
    route_title_snapshot VARCHAR(100),
    active_booking_key INT GENERATED ALWAYS AS (
        CASE WHEN order_status IN (0, 1) AND is_deleted = 0 THEN 1 ELSE NULL END
    ),
    legacy_active_booking_key TINYINT GENERATED ALWAYS AS (
        CASE WHEN session_id IS NULL AND is_deleted = 0 AND order_status IN (0, 1) THEN 1 ELSE NULL END
    ),
    session_pet_active_key TINYINT GENERATED ALWAYS AS (
        CASE WHEN session_id IS NOT NULL AND is_deleted = 0 AND order_status IN (0, 1, 3) THEN 1 ELSE NULL END
    ),
    CONSTRAINT uk_order_user_route_active UNIQUE(user_id, route_id, active_booking_key),
    CONSTRAINT uk_order_legacy_route_active UNIQUE(user_id, route_id, legacy_active_booking_key),
    CONSTRAINT uk_order_session_pet_active UNIQUE(session_id, pet_id, session_pet_active_key),
    CONSTRAINT fk_order_session_route FOREIGN KEY (session_id, route_id) REFERENCES route_session (id, route_id),
    CHECK (order_amount >= 0),
    CHECK (currency = 'CNY')
);
CREATE INDEX idx_order_active ON appointment_order(user_id, route_id, order_status, is_deleted);
CREATE INDEX idx_order_timeout ON appointment_order(order_status, is_deleted, create_time);
CREATE INDEX idx_order_session_route_status ON appointment_order(session_id, route_id, order_status, id);
CREATE INDEX idx_order_pet_session_conflict ON appointment_order(pet_id, is_deleted, order_status, session_id);

CREATE TABLE inventory_compensation_task (
    id BIGINT PRIMARY KEY,
    order_id BIGINT NOT NULL,
    route_id BIGINT NOT NULL,
    session_id BIGINT,
    task_type VARCHAR(32) NOT NULL,
    task_status VARCHAR(16) NOT NULL,
    retry_count INT NOT NULL DEFAULT 0,
    next_retry_time TIMESTAMP NOT NULL,
    last_error VARCHAR(500),
    create_time TIMESTAMP NOT NULL,
    update_time TIMESTAMP NOT NULL,
    CONSTRAINT uk_inventory_task_order_type UNIQUE(order_id, task_type)
);

CREATE INDEX idx_inventory_task_session_retry ON inventory_compensation_task(session_id, task_status, next_retry_time);
CREATE INDEX idx_inventory_task_route_session_status ON inventory_compensation_task(route_id, session_id, task_status);

CREATE TABLE sys_user (
    id BIGINT PRIMARY KEY,
    username VARCHAR(50) NOT NULL UNIQUE,
    password VARCHAR(100) NOT NULL,
    phone VARCHAR(20),
    role_type INT NOT NULL,
    status INT NOT NULL,
    auth_version BIGINT NOT NULL DEFAULT 0,
    create_time TIMESTAMP NOT NULL,
    update_time TIMESTAMP NOT NULL,
    is_deleted INT NOT NULL DEFAULT 0
);
