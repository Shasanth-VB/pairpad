CREATE TABLE IF NOT EXISTS users (
    id            BIGINT AUTO_INCREMENT PRIMARY KEY,
    username      VARCHAR(20) NOT NULL UNIQUE,
    password_hash CHAR(60)    NOT NULL
);

CREATE TABLE IF NOT EXISTS rooms (
    id       BIGINT AUTO_INCREMENT PRIMARY KEY,
    code     CHAR(8)     NOT NULL UNIQUE,
    name     VARCHAR(60) NOT NULL,
    language VARCHAR(20) NOT NULL,
    host_id  BIGINT      NOT NULL,
    content  MEDIUMTEXT  NOT NULL,
    version  BIGINT      NOT NULL DEFAULT 0,
    FOREIGN KEY (host_id) REFERENCES users (id)
);

CREATE TABLE IF NOT EXISTS room_members (
    room_id      BIGINT     NOT NULL,
    user_id      BIGINT     NOT NULL,
    access_level VARCHAR(5) NOT NULL,
    joined_at    TIMESTAMP  NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (room_id, user_id),
    FOREIGN KEY (room_id) REFERENCES rooms (id),
    FOREIGN KEY (user_id) REFERENCES users (id)
);

CREATE TABLE IF NOT EXISTS messages (
    id      BIGINT AUTO_INCREMENT PRIMARY KEY,
    room_id BIGINT        NOT NULL,
    user_id BIGINT        NOT NULL,
    body    VARCHAR(1000) NOT NULL,
    sent_at BIGINT        NOT NULL,
    FOREIGN KEY (room_id) REFERENCES rooms (id),
    FOREIGN KEY (user_id) REFERENCES users (id)
);
