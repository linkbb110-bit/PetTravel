-- 保留原收藏草稿的表名及唯一维度，独立于未交付的历史 SQL。
CREATE TABLE user_favorite (
    id BIGINT PRIMARY KEY,
    user_id BIGINT NOT NULL,
    route_id BIGINT NOT NULL,
    created_at DATETIME(6) NOT NULL,
    UNIQUE KEY uk_user_favorite (user_id,route_id),
    KEY idx_user_favorite_cursor (user_id,id),
    CONSTRAINT fk_favorite_user FOREIGN KEY (user_id) REFERENCES sys_user(id),
    CONSTRAINT fk_favorite_route FOREIGN KEY (route_id) REFERENCES camp_route(id)
) ENGINE=InnoDB;

CREATE TABLE member_file (
    id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    user_id BIGINT NOT NULL,
    media_type VARCHAR(24) CHARACTER SET ascii NOT NULL,
    length_bytes INT NOT NULL,
    created_at DATETIME(6) NOT NULL,
    CONSTRAINT fk_member_file_user FOREIGN KEY (user_id) REFERENCES sys_user(id),
    CONSTRAINT ck_member_file_type CHECK (media_type IN ('image/png','image/jpeg')),
    CONSTRAINT ck_member_file_size CHECK (length_bytes > 0 AND length_bytes <= 3145728)
) ENGINE=InnoDB;

ALTER TABLE pet_qualification
    ADD COLUMN file_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin,
    ADD CONSTRAINT fk_qualification_file FOREIGN KEY (file_id) REFERENCES member_file(id);

CREATE TABLE member_notice (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    user_id BIGINT NOT NULL,
    order_id BIGINT NOT NULL,
    kind VARCHAR(24) CHARACTER SET ascii NOT NULL,
    message VARCHAR(160) NOT NULL,
    created_at DATETIME(6) NOT NULL,
    read_at DATETIME(6),
    UNIQUE KEY uk_member_notice (user_id,order_id,kind),
    KEY idx_member_notice_list (user_id,id),
    CONSTRAINT fk_member_notice_order FOREIGN KEY (order_id) REFERENCES appointment_order(id)
) ENGINE=InnoDB;

CREATE TABLE appointment_checkin (
    order_id BIGINT PRIMARY KEY,
    operator_id BIGINT NOT NULL,
    checked_in_at DATETIME(6) NOT NULL,
    CONSTRAINT fk_checkin_order FOREIGN KEY (order_id) REFERENCES appointment_order(id)
) ENGINE=InnoDB;

CREATE TABLE route_review (
    order_id BIGINT PRIMARY KEY,
    public_id BIGINT NOT NULL UNIQUE,
    user_id BIGINT NOT NULL,
    route_id BIGINT NOT NULL,
    rating TINYINT NOT NULL,
    comment VARCHAR(500) NOT NULL,
    created_at DATETIME(6) NOT NULL,
    revised_at DATETIME(6) NOT NULL,
    KEY idx_review_route (route_id,public_id),
    CONSTRAINT fk_review_order FOREIGN KEY (order_id) REFERENCES appointment_order(id),
    CONSTRAINT ck_review_rating CHECK (rating BETWEEN 1 AND 5)
) ENGINE=InnoDB;
