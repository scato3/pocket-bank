#!/bin/sh
# 앱 전용 DB 계정(pocketbank_app)을 만든다. 권한은 Flyway 마이그레이션(V11)이 준다
# 이 폴더의 스크립트는 DB 를 처음 만들 때(빈 데이터 폴더)만 돈다. 이미 만든 로컬 볼륨에는 돌지 않는다
# superuser 가 아니어야 한다. superuser 는 원장 append-only 트리거를 끌 수 있다(V10)
# 비밀번호는 환경변수로만 받는다. psql 변수(:'app_password')로 넘겨 따옴표가 섞여도 SQL 이 깨지지 않는다
set -eu
psql -v ON_ERROR_STOP=1 -v app_password="$POSTGRES_APP_PASSWORD" \
    --username "$POSTGRES_USER" --dbname "$POSTGRES_DB" <<'SQL'
CREATE ROLE pocketbank_app LOGIN PASSWORD :'app_password' NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION;
SQL
