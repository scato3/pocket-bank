-- 로그인 사용자. id 는 access token 의 sub 다
CREATE TABLE users (
    id            UUID         NOT NULL,
    login_id      VARCHAR(20)  NOT NULL,
    password_hash VARCHAR(100) NOT NULL,
    created_at    TIMESTAMPTZ  NOT NULL,
    CONSTRAINT pk_users PRIMARY KEY (id),
    CONSTRAINT uq_users_login_id UNIQUE (login_id),
    CONSTRAINT ck_users_login_id CHECK (login_id ~ '^[a-z0-9]{4,20}$')
);

-- refresh token. 원문은 두지 않고 SHA-256 만 둔다. 한 번 쓰면 used_at 이 찍히고 새 토큰으로 바뀐다
CREATE TABLE refresh_tokens (
    id         BIGINT GENERATED ALWAYS AS IDENTITY,
    user_id    UUID        NOT NULL,
    token_hash VARCHAR(64) NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    used_at    TIMESTAMPTZ,
    revoked_at TIMESTAMPTZ,
    CONSTRAINT pk_refresh_tokens PRIMARY KEY (id),
    CONSTRAINT uq_refresh_tokens_token_hash UNIQUE (token_hash),
    CONSTRAINT fk_refresh_tokens_user FOREIGN KEY (user_id) REFERENCES users (id),
    CONSTRAINT ck_refresh_tokens_token_hash CHECK (token_hash ~ '^[0-9a-f]{64}$')
);

CREATE INDEX ix_refresh_tokens_user ON refresh_tokens (user_id);

GRANT SELECT, INSERT ON users TO pocketbank_channel_app;
GRANT SELECT, INSERT ON refresh_tokens TO pocketbank_channel_app;
GRANT UPDATE (used_at, revoked_at) ON refresh_tokens TO pocketbank_channel_app;
