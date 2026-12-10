#!/bin/sh
# 알림 서비스(notification-service) 전용 database 와 계정(소유자 = Flyway, 앱 = 실행)을 만든다
# 이미 있는 로컬 볼륨에는 자동으로 돌지 않는다: docker compose exec postgres sh /docker-entrypoint-initdb.d/03-create-notification-db.sh
set -eu
psql -v ON_ERROR_STOP=1 \
    -v owner_password="$POSTGRES_NOTIFICATION_PASSWORD" \
    -v app_password="$POSTGRES_NOTIFICATION_APP_PASSWORD" \
    --username "$POSTGRES_USER" --dbname "$POSTGRES_DB" <<'SQL'
CREATE ROLE pocketbank_notification LOGIN PASSWORD :'owner_password' NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION;
CREATE ROLE pocketbank_notification_app LOGIN PASSWORD :'app_password' NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION;
CREATE DATABASE pocketbank_notification OWNER pocketbank_notification;
REVOKE CONNECT ON DATABASE pocketbank_notification FROM PUBLIC;
GRANT CONNECT ON DATABASE pocketbank_notification TO pocketbank_notification_app;
SQL
