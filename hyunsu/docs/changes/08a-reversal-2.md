# 레슨 8a · ②-a 앱 전용 DB 계정과 권한 (V11)

- 범위: 권한이 좁은 앱 전용 계정 `pocketbank_app`을 만들고(DB 초기화 스크립트) 권한을 준다(V11). **앱은 아직 기존 계정(소유자·superuser)으로 붙는다.** 앱 접속을 이 계정으로 바꾸는 일은 ②-b
- 상태: 커밋 전
- 사용자 결정: append-only를 트리거(①)와 계정 권한 둘 다로 지킨다 / 구현은 로그인 계정 두 개(Flyway는 소유자, 앱은 앱 계정)
- 파일: 초기화 스크립트(새), 마이그레이션 V11(새), `compose.yaml`, `.env.example`, 테스트 2개(`TestcontainersConfiguration`, 새 `AppDbRolePrivilegeTest`). 한도를 넘은 이유: 계정을 만드는 곳(로컬·테스트)과 권한을 주는 곳(V11), 그것을 확인하는 테스트가 함께 있어야 동작한다

---

## ⚠️ 로컬에서 하실 일

`compose.yaml`이 이제 `POSTGRES_APP_PASSWORD`를 요구한다. 없으면 `bootRun`이 docker compose 단계에서 멈춘다.

1. `.env`에 앱 계정 비밀번호를 넣는다(따옴표 없이). 소유자 비밀번호(`POSTGRES_PASSWORD`)와 다른 값을 쓴다.
   ```
   openssl rand -hex 16     # 출력값을 .env 의 POSTGRES_APP_PASSWORD= 뒤에 붙인다
   ```
2. **이미 만든 로컬 DB 볼륨이 있으면** 초기화 스크립트가 돌지 않아 계정이 생기지 않는다. 앱을 띄우면 V11이 계정을 "로그인 불가"로 만들어 둔다. 둘 중 하나를 한다.
   - 로컬 데이터를 버려도 되면: `docker compose down -v` 뒤 다시 띄운다(스크립트가 돈다).
   - 데이터를 남기려면: 소유자 계정으로 접속해 직접 준다. 비밀번호는 위에서 만든 값.
     ```
     docker compose exec postgres psql -U "$POSTGRES_USER" -d "$POSTGRES_DB" \
       -c "ALTER ROLE pocketbank_app LOGIN PASSWORD '<위에서 만든 값>'"
     ```
   ②-a까지는 앱이 아직 소유자 계정으로 붙어 이 단계를 안 해도 앱은 뜬다. ②-b부터는 꼭 필요하다.

---

## 설계 선택

1. **문제:** ①의 트리거는 superuser가 `session_replication_role`로 끌 수 있다. 지금 앱 계정이 superuser이자 테이블 소유자라, 앱 코드(또는 SQL 인젝션)가 원장을 고칠 길이 남아 있다.
2. **추천(구현): 로그인 계정 두 개.** 테이블 소유자(Flyway)와 앱 계정을 나누고, 앱 계정은 superuser가 아니며 원장은 SELECT·INSERT(전표는 `status` UPDATE만)만 갖는다.
   - 계정은 **DB 초기화 스크립트**가 만든다. 비밀번호를 마이그레이션 기록에 남기지 않으려고 계정 생성과 권한 부여를 나눴다. 로컬(compose)과 테스트(Testcontainers)가 같은 스크립트를 쓴다.
   - 권한은 **Flyway 마이그레이션(V11)**이 준다. 테이블이 생기는 곳과 같은 이력에 권한이 남는다.
3. **다른 방식**

| 방식 | 판단 |
|---|---|
| 계정 하나 + 접속 때 `SET ROLE`(접속 파라미터) | 설정이 거의 안 바뀌지만 세션이 `RESET ROLE`로 돌아갈 수 있어 공격은 못 막는다. 사용자는 계정 두 개를 골랐다 |
| `ALTER DEFAULT PRIVILEGES`로 새 테이블에 권한 자동 부여 | 테이블을 더할 때 GRANT를 잊을 일이 없지만 "원장은 INSERT만, 전표는 status만" 같은 테이블·컬럼별 최소 권한을 표현할 수 없다 |
| 계정도 마이그레이션에서 비밀번호와 함께 만들기 | 비밀번호가 마이그레이션 파일이나 Flyway 자리표시자 기록에 남는다 |
| 운영처럼 계정을 IaC(Terraform 등)로 만들기 | 운영에서는 이 방식이 일반적이다. V11의 DO 블록은 계정이 이미 있으면 건너뛰어 그대로 쓸 수 있다 |

4. **바꿀 시점:** 운영 배포 레슨에서 계정·비밀번호를 비밀 관리 도구와 IaC로 옮기고, V11의 계정 생성 DO 블록은 빼도 된다.

**권한 표(V11)**

| 대상 | 권한 | 이유 |
|---|---|---|
| `accounts` | SELECT, INSERT, UPDATE(`owner_name`, `balance`, `status`) | 개설·잔액·상태 변경. DELETE 없음(해지도 상태 변경). 계좌번호·개설 시각은 Hibernate가 UPDATE에 넣지 않아(`updatable = false`) 권한도 안 준다 |
| `account_number_seq` | USAGE | `nextval` |
| `journal_entries`, `journal_lines` | SELECT, INSERT | 원장은 추가만 |
| `journal_entries` | UPDATE(`status`) | 취소 표시만 |
| `ledger_accounts` | SELECT | 대사가 읽는다 |

- 기본 키(IDENTITY) 시퀀스는 INSERT 권한만으로 번호를 받는다(`INSERT … RETURNING id`로 확인). `currval`로 시퀀스를 직접 읽으면 시퀀스 권한이 따로 필요해 테스트도 앱처럼 `RETURNING`으로 바꿨다.
- 외래 키 검사는 참조 테이블 소유자 권한으로 돌아 따로 SELECT를 줄 필요가 없다(서브 에이전트, PG 문서 기준).
- **함정:** 새 테이블·시퀀스를 만드는 마이그레이션은 이 계정 권한도 함께 줘야 한다. 빠뜨리면 ②-b부터 앱이 "permission denied"로 실패한다(V11 주석).
- **함정(로컬 학습 한정):** 초기화 스크립트는 비밀번호를 `psql -v` 인자로 넘겨, 초기화하는 짧은 동안 컨테이너 안 프로세스 목록(`ps`)에 보인다. 계정 생성이 실패하면 서버 로그에 문장이 남을 수 있다(확인 안 함). 운영에서는 IaC·비밀 관리 도구가 계정을 만든다.

```diff
diff --git a/hyunsu/.env.example b/hyunsu/.env.example
index 11fa899..8ed0521 100644
--- a/hyunsu/.env.example
+++ b/hyunsu/.env.example
@@ -3,6 +3,8 @@
 POSTGRES_DB=pocketbank
 POSTGRES_USER=pocketbank
 POSTGRES_PASSWORD=change-me-local-only
+# 앱 전용 DB 계정(pocketbank_app) 비밀번호. 위 계정(소유자)과 다른 값을 쓴다. 직접 만들어 넣는다: openssl rand -hex 16
+POSTGRES_APP_PASSWORD=
 # 거래 내역 커서 암호화 키(AES-256, Base64 32바이트). 직접 만들어 넣는다: openssl rand -base64 32
 # 따옴표·export 없이 KEY=값 으로 쓴다. 앱이 이 파일을 properties 형식으로도 읽어 따옴표까지 값이 된다
 POCKETBANK_CURSOR_KEY=
diff --git a/hyunsu/compose.yaml b/hyunsu/compose.yaml
index cdff57d..8208d2f 100644
--- a/hyunsu/compose.yaml
+++ b/hyunsu/compose.yaml
@@ -7,10 +7,15 @@ services:
       POSTGRES_DB: ${POSTGRES_DB:?cp .env.example .env 를 먼저 실행하세요}
       POSTGRES_USER: ${POSTGRES_USER:?cp .env.example .env 를 먼저 실행하세요}
       POSTGRES_PASSWORD: ${POSTGRES_PASSWORD:?cp .env.example .env 를 먼저 실행하세요}
+      # 앱 전용 계정(pocketbank_app) 비밀번호. 아래 초기화 스크립트가 DB 를 처음 만들 때 계정을 만든다
+      POSTGRES_APP_PASSWORD: ${POSTGRES_APP_PASSWORD:?.env 에 POSTGRES_APP_PASSWORD 를 넣으세요(.env.example 참고)}
       # TZ 는 DB 를 처음 만들 때(initdb)만 서버 설정에 들어간다. 이미 만든 볼륨에는 적용되지 않는다
       TZ: UTC
       # PGTZ 는 psql 세션용. 앱(JDBC)은 JVM 시간대를 쓴다
       PGTZ: UTC
+    volumes:
+      # 처음 만들 때(빈 볼륨)만 실행된다. 이미 있는 로컬 볼륨에는 계정이 생기지 않는다(docs/changes/08a-reversal-2.md 의 안내 참고)
+      - ./docker/postgres/initdb:/docker-entrypoint-initdb.d:ro
     ports:
       # 호스트 포트를 고정하지 않아 다른 프로젝트의 5432 와 충돌하지 않는다
       - '5432'
diff --git a/hyunsu/docker/postgres/initdb/01-create-app-role.sh b/hyunsu/docker/postgres/initdb/01-create-app-role.sh
new file mode 100644
--- /dev/null
+++ b/hyunsu/docker/postgres/initdb/01-create-app-role.sh
+#!/bin/sh
+# 앱 전용 DB 계정(pocketbank_app)을 만든다. 권한은 Flyway 마이그레이션(V11)이 준다
+# 이 폴더의 스크립트는 DB 를 처음 만들 때(빈 데이터 폴더)만 돈다. 이미 만든 로컬 볼륨에는 돌지 않는다
+# superuser 가 아니어야 한다. superuser 는 원장 append-only 트리거를 끌 수 있다(V10)
+# 비밀번호는 환경변수로만 받는다. psql 변수(:'app_password')로 넘겨 따옴표가 섞여도 SQL 이 깨지지 않는다
+set -eu
+psql -v ON_ERROR_STOP=1 -v app_password="$POSTGRES_APP_PASSWORD" \
+    --username "$POSTGRES_USER" --dbname "$POSTGRES_DB" <<'SQL'
+CREATE ROLE pocketbank_app LOGIN PASSWORD :'app_password' NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION;
+SQL
diff --git a/hyunsu/src/main/resources/db/migration/V11__grant_app_role.sql b/hyunsu/src/main/resources/db/migration/V11__grant_app_role.sql
new file mode 100644
--- /dev/null
+++ b/hyunsu/src/main/resources/db/migration/V11__grant_app_role.sql
+-- 앱 전용 계정(pocketbank_app) 권한. 레슨 8a 사용자 결정: 원장 append-only 를 트리거(V10)와 계정 권한 둘 다로 지킨다
+-- 계정 자체는 DB 초기화 스크립트(docker/postgres/initdb/01-create-app-role.sh)가 비밀번호와 함께 만든다. 비밀번호를 마이그레이션에
+-- 넣지 않으려고 나눴다. 계정이 없는 DB(초기화 스크립트가 돌지 않은 기존 볼륨 등)에서도 이 마이그레이션이 실패하지 않게
+-- 로그인할 수 없는 계정으로 먼저 만들어 둔다(로그인·비밀번호 주는 법: docs/changes/08a-reversal-2.md)
+-- 운영에서는 계정을 인프라가 만들고 이 DO 블록은 건너뛴다(Flyway 계정에 CREATEROLE 이 없어도 계정이 이미 있으면 통과한다)
+-- 함정: 새 테이블·시퀀스를 만드는 마이그레이션은 이 계정 권한도 함께 줘야 한다. 빠뜨리면 앱이 "permission denied"로 실패한다
+DO $$
+BEGIN
+    IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'pocketbank_app') THEN
+        CREATE ROLE pocketbank_app NOLOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION;
+    END IF;
+END;
+$$;
+
+GRANT USAGE ON SCHEMA public TO pocketbank_app;
+
+-- 계좌: 개설과 잔액·상태 변경. DELETE 는 없다(해지도 상태 변경이다)
+-- UPDATE 는 Hibernate 가 실제로 쓰는 컬럼만 준다. 계좌번호·개설 시각은 updatable = false 라 UPDATE 에 들어가지 않는다
+-- 잠금 조회(SELECT … FOR NO KEY UPDATE)는 이 컬럼 UPDATE 권한으로 된다(확인: AppDbRolePrivilegeTest)
+GRANT SELECT, INSERT ON accounts TO pocketbank_app;
+GRANT UPDATE (owner_name, balance, status) ON accounts TO pocketbank_app;
+GRANT USAGE ON SEQUENCE account_number_seq TO pocketbank_app;
+
+-- 원장: 추가만. 전표는 취소 표시(status)만 바꿀 수 있다. 기본 키(IDENTITY)는 INSERT 권한만으로 번호를 받는다(확인: AppDbRolePrivilegeTest)
+GRANT SELECT, INSERT ON journal_entries, journal_lines TO pocketbank_app;
+GRANT UPDATE (status) ON journal_entries TO pocketbank_app;
+
+-- 계정과목표는 읽기만(대사가 읽는다)
+GRANT SELECT ON ledger_accounts TO pocketbank_app;
```

## 재현 → 수정

| 재현 (실패) | 수정 | 결과 |
|---|---|---|
| 앱 계정으로 로그인: `28P01 password authentication failed for user "pocketbank_app"`(계정 없음) | 초기화 스크립트 + compose·Testcontainers에 연결 | 로그인됨 |
| 로그인은 되지만 허용할 작업도 모두 거부: `permission denied for sequence account_number_seq` | V11 권한 | 통과 |
| (검증) 권한을 일부러 더 주면(`GRANT UPDATE, DELETE ON journal_lines`) 거부 테스트 2개가 실패 → 확인 뒤 되돌림 | — | 거부 테스트가 권한 과다를 잡는다 |

## 테스트 변경

| 파일 | 변경 |
|---|---|
| `AppDbRolePrivilegeTest`(새 파일) | 앱 계정으로 직접 로그인. superuser 아님. 허용: `nextval`, 계좌 INSERT·잠금 조회(`FOR NO KEY UPDATE`)·잔액/상태 UPDATE, 전표·줄 INSERT, 전표 `status` UPDATE, 계정과목표 SELECT. 거부(42501, 11개): 줄 UPDATE·DELETE·TRUNCATE, 전표 시각 UPDATE·DELETE, 계좌 DELETE·계좌번호/개설 시각 UPDATE, `SET session_replication_role`, `DROP TABLE`, Flyway 기록 SELECT. 확인마다 커넥션을 따로 열고 자동 커밋을 꺼 닫힐 때 롤백된다 |
| `TestcontainersConfiguration` | 앱 계정 이름 상수, JVM마다 무작위 비밀번호, 초기화 스크립트를 컨테이너에 복사 |

## 검증

- **`./gradlew check --rerun-tasks`:** 종료 코드 0, 테스트 300개 통과, Spring 컨텍스트 6개 그대로

| 구분 | 내용 | 처리 |
|---|---|---|
| MUST FIX | 없음. psql은 따옴표 heredoc(`<<'SQL'`)에서도 `:'app_password'`를 치환하고 인용도 맞다. PG15부터 public 스키마 CREATE가 회수돼 있고 DROP은 소유자만 된다 | — |
| SHOULD IMPROVE | 주석이 가리키는 "문서의 안내"가 없다. 기존 볼륨이면 계정이 로그인 불가로 생긴다 | 위 "로컬에서 하실 일" |
| SHOULD IMPROVE | 계좌 UPDATE가 테이블 단위라 계좌번호·개설 시각도 바꿀 수 있다 | `UPDATE(owner_name, balance, status)`로 좁히고 잠금 조회·거부 테스트 추가 |
| SHOULD IMPROVE | 비밀번호가 초기화 중 `ps`에 보일 수 있다 | 문서에 함정으로 기록(로컬 학습 한정) |
| ALTERNATIVE | `ALTER DEFAULT PRIVILEGES` | 위 표. 최소 권한이 흐려져 명시적 GRANT 유지 |
| DEFER | `JournalEntryEntity`에 `status`·`reversal_of`를 매핑할 때 `reversal_of`는 `updatable = false`. 아니면 Hibernate UPDATE에 섞여 `UPDATE(status)` 권한에 걸린다 | ③. ②-b에서 앱이 이 계정으로 돌면 JPA 경로가 실제로 확인된다 |
| DEFER | 운영에서 V11의 계정 생성 DO 블록은 Flyway 계정에 CREATEROLE이 필요하다 | 운영 레슨에서 계정은 IaC로 |

## 바뀐 파일

```
 M .env.example
 M ROADMAP.md
 M compose.yaml
 M docs/changes/08a-reversal.md
 M src/test/java/com/pocketbank/TestcontainersConfiguration.java
?? docker/postgres/initdb/01-create-app-role.sh
?? docs/changes/08a-reversal-2.md
?? src/main/resources/db/migration/V11__grant_app_role.sql
?? src/test/java/com/pocketbank/account/AppDbRolePrivilegeTest.java
```

## 남은 작업

②-b 앱 접속을 앱 계정으로 바꾸기(Flyway는 소유자, 앱은 `pocketbank_app`, 테스트 정리는 소유자 커넥션) → ③ 역분개 도메인 → ④ 취소 서비스 → ⑤ 취소 HTTP API
