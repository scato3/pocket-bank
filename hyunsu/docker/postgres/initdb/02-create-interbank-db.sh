#!/bin/sh
# 대외계 서비스(interbank-service) 전용 database 와 계정(소유자 = Flyway, 앱 = 실행)을 만든다
# 서비스마다 자기 database 에만 접속한다. 다른 서비스의 테이블은 API 로만 본다
# 이미 있는 로컬 볼륨에는 자동으로 돌지 않는다: docker compose exec postgres sh /docker-entrypoint-initdb.d/02-create-interbank-db.sh
set -eu
psql -v ON_ERROR_STOP=1 \
    -v owner_password="$POSTGRES_INTERBANK_PASSWORD" \
    -v app_password="$POSTGRES_INTERBANK_APP_PASSWORD" \
    -v account_db="$POSTGRES_DB" \
    --username "$POSTGRES_USER" --dbname "$POSTGRES_DB" <<'SQL'
CREATE ROLE pocketbank_interbank LOGIN PASSWORD :'owner_password' NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION;
CREATE ROLE pocketbank_interbank_app LOGIN PASSWORD :'app_password' NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION;
CREATE DATABASE pocketbank_interbank OWNER pocketbank_interbank;
-- 기본값은 모든 계정(PUBLIC)이 어느 database 에나 접속할 수 있다. 서비스 계정끼리 서로의 database 에 들어가지 못하게 한다
REVOKE CONNECT ON DATABASE pocketbank_interbank FROM PUBLIC;
GRANT CONNECT ON DATABASE pocketbank_interbank TO pocketbank_interbank_app;
REVOKE CONNECT ON DATABASE :"account_db" FROM PUBLIC;
GRANT CONNECT ON DATABASE :"account_db" TO pocketbank_app;
SQL
