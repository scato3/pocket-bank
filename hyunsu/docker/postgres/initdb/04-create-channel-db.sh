#!/bin/sh
# 채널계(channel-service) 전용 database 와 계정(소유자 = Flyway, 앱 = 실행)을 만든다. 사용자·로그인 토큰을 둔다
# 이미 있는 로컬 볼륨에는 자동으로 돌지 않는다: docker compose exec postgres sh /docker-entrypoint-initdb.d/04-create-channel-db.sh
set -eu
psql -v ON_ERROR_STOP=1 \
    -v owner_password="$POSTGRES_CHANNEL_PASSWORD" \
    -v app_password="$POSTGRES_CHANNEL_APP_PASSWORD" \
    --username "$POSTGRES_USER" --dbname "$POSTGRES_DB" <<'SQL'
CREATE ROLE pocketbank_channel LOGIN PASSWORD :'owner_password' NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION;
CREATE ROLE pocketbank_channel_app LOGIN PASSWORD :'app_password' NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION;
CREATE DATABASE pocketbank_channel OWNER pocketbank_channel;
REVOKE CONNECT ON DATABASE pocketbank_channel FROM PUBLIC;
GRANT CONNECT ON DATABASE pocketbank_channel TO pocketbank_channel_app;
SQL
