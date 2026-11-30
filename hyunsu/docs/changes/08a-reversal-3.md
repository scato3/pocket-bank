# 레슨 8a · ②-b 앱 접속을 앱 전용 계정으로

- 범위: 앱 커넥션 풀은 `pocketbank_app`(②-a에서 만든 최소 권한 계정), Flyway는 테이블 소유자 계정으로 접속하게 바꾼다. 로컬(compose)·테스트(Testcontainers) 모두
- 상태: 커밋 전
- 사용자 결정: 자동 접속 정보(docker compose·`@ServiceConnection`)를 끄고 `application.yml` 설정값으로 접속한다
- 파일: 설정 3개(`application.yml`, `compose.yaml`, `.env.example`), 테스트 설정 2개(`TestcontainersConfiguration`, 새 `src/test/resources/application.properties`), 테스트 유틸 1개(`TestAccounts`), 테스트 8개(주석만 고친 `AccountRepositoryTest` 포함), `CLAUDE.md`. 한도를 넘은 이유: 접속 계정을 바꾸는 순간 소유자 권한에 기대던 테스트(정리 DELETE, 트리거 확인, TRUNCATE)가 한꺼번에 깨져 나눠 커밋하면 `check`가 빨간 상태로 남는다. 테스트 8개 중 5개는 `TestAccounts.deleteAll` 인자가 줄어든 기계적 변경이다

---

## ⚠️ 로컬에서 하실 일 (이번 묶음부터 꼭 필요)

1. **`.env`에 `POSTGRES_APP_PASSWORD`를 넣는다.** 확인해 보니 지금 `.env`에는 이 값이 없다(정리 중 `docker compose`가 "required variable POSTGRES_APP_PASSWORD is missing a value"로 멈췄다. `.env` 파일은 열어 보지 않았다).
   ```
   openssl rand -hex 16     # 출력값을 .env 의 POSTGRES_APP_PASSWORD= 뒤에 (따옴표 없이)
   ```
2. **기존 로컬 볼륨**은 초기화 스크립트가 돌지 않아 `pocketbank_app`이 로그인할 수 없다. 둘 중 하나(자세한 명령은 `08a-reversal-2.md`).
   - `docker compose down -v` 뒤 `./gradlew bootRun`(로컬 데이터 삭제)
   - `ALTER ROLE pocketbank_app LOGIN PASSWORD '<1번 값>'`
3. **호스트 포트가 바뀐다.** 전에는 임의 포트였고 이제 `127.0.0.1:55432`로 고정된다. DB 도구로 붙을 때 이 포트를 쓴다. `.env.example`처럼 `.env`에 `POSTGRES_PORT=55432`를 넣어 두면 compose와 앱이 같은 값을 읽는다. 이미 쓰는 포트면 이 값을 바꾼다(빈 값으로 두지 않는다).
4. 기존 컨테이너는 포트 설정이 달라 docker compose가 새로 만든다(볼륨은 그대로).

---

## 설계 선택

1. **문제:** Boot의 자동 접속 정보(docker compose, `@ServiceConnection`)는 컨테이너의 계정 하나(`POSTGRES_USER`, 소유자·superuser)만 준다. 앱과 Flyway가 모두 이 계정으로 붙었다(재현: 앱 커넥션의 `current_user`가 `test`).
2. **확인한 사실(spring-boot 4.1.2 소스):**
   - `spring.datasource.hikari.username`을 적어도 `HikariJdbcConnectionDetailsBeanPostProcessor`가 자동 접속 정보의 계정으로 다시 덮어쓴다.
   - Flyway는 `spring.flyway.user`가 있고 `url`이 없으면 앱 DataSource 주소에 그 계정으로 따로 접속한다(`DataSourceBuilder.derivedFrom`). 앱 커넥션 풀은 쓰지 않는다.
   - compose 서비스에 `org.springframework.boot.ignore` 라벨을 달면 자동 접속 정보도 안 만들고 준비 확인도 건너뛴다. Boot는 `docker compose up --wait`로 띄워 compose `healthcheck`가 대신 기다린다.
   - `@JdbcTest`·`@DataJpaTest`는 `@ServiceConnection`이 없으면 DataSource를 내장 DB로 바꾸려다 실패한다. 접속 정보를 넣는 `DynamicPropertyRegistrar` 빈은 그 판단보다 늦게 돈다(spring-boot-jdbc-test `TestDatabaseAutoConfiguration`).
3. **추천(구현): 자동 접속 정보를 끄고 설정값으로.** 운영과 같은 모양(`spring.datasource.*` = 앱 계정, `spring.flyway.user/password` = 소유자)이라 설정이 눈에 다 보인다.
4. **다른 방식**

| 방식 | 판단 |
|---|---|
| 자동 접속 정보 유지 + 직접 만든 `BeanPostProcessor`로 계정만 바꾸기 | 포트 고정이 필요 없고 코드가 짧지만, 운영 코드가 Boot 내부 후처리 순서(`HIGHEST_PRECEDENCE + 2`)에 기댄다 |
| 앱 계정용 `@Primary JdbcConnectionDetails` 빈 | Boot 공식 확장점이지만 자동 생성 빈과 같은 타입이 둘이라 주입 관계가 헷갈린다 |
| 테스트 클래스마다 `@DynamicPropertySource` | 내장 DB 교체 판단 전에 들어가 `spring.test.database.replace`가 필요 없지만, 클래스 11개에 같은 메서드를 반복해야 한다 |

5. **바꿀 시점:** 운영 배포 레슨에서 `SPRING_DATASOURCE_*`·`SPRING_FLYWAY_*` 환경변수와 비밀 관리 도구로 값을 준다. 키 이름은 그대로다.

**테스트 쪽 구성**

| 무엇 | 계정 | 이유 |
|---|---|---|
| 앱 경로 테스트(서비스·API·저장소·동시성) | `pocketbank_app` | 운영과 같은 권한으로 돌아 권한 누락(②-a 함정)을 테스트가 잡는다 |
| `JournalTableConstraintTest`(`CONNECT_AS_OWNER`) | 소유자 | 트리거·제약이 막는지가 요점이다. 앱 계정으로는 권한(42501)에서 먼저 막혀 트리거를 볼 수 없다(변이: 플래그를 빼자 10개 실패) |
| `TestAccounts.delete`, `JournalCommitTest`의 TRUNCATE | 소유자 접속(`ownerDataSource()`)을 따로 연다 | 원장 삭제·트리거 끄기는 앱 계정에 권한이 없다 |

- **함정:** `.env`에 `POSTGRES_PORT=`처럼 빈 값을 두면 compose(`${POSTGRES_PORT:-55432}`)는 기본값을 쓰지만 Spring(`${POSTGRES_PORT:55432}`)은 빈 문자열을 써서 접속 주소가 `localhost:/pocketbank`가 된다. `.env.example`에 값을 채워 넣어 두 도구가 같은 값을 읽게 했다(서브 에이전트 지적).
- **함정:** `pg_isready`를 `-h` 없이 쓰면 초기화 스크립트가 도는 동안(임시 서버가 소켓으로만 받는다) 준비됐다고 나와, 계정이 생기기 전에 앱이 붙을 수 있다.

## diff (설정·CLAUDE.md)

- `application.yml`: 앱은 `pocketbank_app`, Flyway는 소유자. 포트·DB 이름·비밀번호는 `.env`에서 읽는다. `${POSTGRES_DB}`·`${POSTGRES_APP_PASSWORD}`는 기본값이 없어 값이 없으면 시작할 때 바로 실패한다
- `compose.yaml`: 자동 접속 정보 끄기(ignore 라벨), `healthcheck`(그 대신 `up --wait`이 기다림), 호스트 포트 고정(127.0.0.1만)
- `.env.example`: `POSTGRES_PORT`
- `CLAUDE.md`: 기술 결정의 테스트 접속 방식과 계정 분리 규칙

```diff
diff --git a/hyunsu/.env.example b/hyunsu/.env.example
index 8ed0521..e5a0ffd 100644
--- a/hyunsu/.env.example
+++ b/hyunsu/.env.example
@@ -5,6 +5,8 @@ POSTGRES_USER=pocketbank
 POSTGRES_PASSWORD=change-me-local-only
 # 앱 전용 DB 계정(pocketbank_app) 비밀번호. 위 계정(소유자)과 다른 값을 쓴다. 직접 만들어 넣는다: openssl rand -hex 16
 POSTGRES_APP_PASSWORD=
+# 로컬 DB 호스트 포트. 다른 프로그램이 쓰고 있으면 바꾼다. 빈 값으로 두지 않는다(Spring 은 키가 없을 때만 기본값을 써 접속 주소가 깨진다)
+POSTGRES_PORT=55432
 # 거래 내역 커서 암호화 키(AES-256, Base64 32바이트). 직접 만들어 넣는다: openssl rand -base64 32
 # 따옴표·export 없이 KEY=값 으로 쓴다. 앱이 이 파일을 properties 형식으로도 읽어 따옴표까지 값이 된다
 POCKETBANK_CURSOR_KEY=
diff --git a/hyunsu/CLAUDE.md b/hyunsu/CLAUDE.md
index 671f87e..187e0cb 100644
--- a/hyunsu/CLAUDE.md
+++ b/hyunsu/CLAUDE.md
@@ -7,7 +7,8 @@ Java + Spring Boot로 은행 서비스를 처음부터 만드는 학습 프로
 
 - Java 25 (LTS), Spring Boot는 start.spring.io 기본 안정판 (SNAPSHOT · M 버전 금지)
 - 빌드: **Gradle Kotlin DSL** (`./gradlew`, `build.gradle.kts`). `pom.xml`을 만들지 않는다
-- DB: **PostgreSQL**, 로컬은 docker compose + `spring-boot-docker-compose`, 테스트는 Testcontainers + `@ServiceConnection`
+- DB: **PostgreSQL**, 로컬은 docker compose + `spring-boot-docker-compose`(자동 접속 정보는 끄고 `application.yml`에 접속 정보), 테스트는 Testcontainers + `DynamicPropertyRegistrar`
+  - 앱은 권한이 좁은 `pocketbank_app`, Flyway는 테이블 소유자 계정으로 접속한다(레슨 8a ②-b 사용자 결정). 새 테이블·시퀀스를 만드는 마이그레이션은 앱 계정 권한도 함께 준다
 - H2 사용 금지 (락 동작이 다르다)
 - 스키마는 Flyway로만 바꾼다. `ddl-auto`는 `validate`
 - 조회: 단순 조회는 Spring Data 저장소(쿼리 메서드), 조인·동적 조건이 있는 복잡한 조회는 **QueryDSL**(OpenFeign 포크 `io.github.openfeign.querydsl`)로 쓴다. JdbcClient 순수 SQL은 QueryDSL로 표현하기 어려운 경우(엔티티가 없는 테이블, 복잡한 집계)에만 이유를 적고 쓴다. 잠금 조회(`@Lock`)와 DB 함수 호출(`nextval` native `@Query`)은 Spring Data 저장소에 둔다 (레슨 7에서 사용자 결정)
diff --git a/hyunsu/compose.yaml b/hyunsu/compose.yaml
index 8208d2f..319c4c1 100644
--- a/hyunsu/compose.yaml
+++ b/hyunsu/compose.yaml
@@ -1,4 +1,4 @@
-# ./gradlew bootRun 하면 spring-boot-docker-compose 가 띄우고 접속 정보를 컨테이너에서 읽는다 (application.yml 에 비밀번호가 없는 이유)
+# ./gradlew bootRun 하면 spring-boot-docker-compose 가 띄운다. 접속 정보는 application.yml 이 .env 에서 읽는다
 services:
   postgres:
     # 테스트(TestcontainersConfiguration)와 같은 이미지. latest 는 메이저 버전이 바뀌어 데이터 폴더가 안 맞을 수 있다
@@ -16,6 +16,15 @@ services:
     volumes:
       # 처음 만들 때(빈 볼륨)만 실행된다. 이미 있는 로컬 볼륨에는 계정이 생기지 않는다(docs/changes/08a-reversal-2.md 의 안내 참고)
       - ./docker/postgres/initdb:/docker-entrypoint-initdb.d:ro
+    labels:
+      # 자동 접속 정보를 끈다(이유: application.yml). 이 라벨이 붙으면 Boot 가 준비될 때까지 기다리지도 않는다. 그래서 아래 healthcheck 로 docker compose up --wait 이 기다린다
+      org.springframework.boot.ignore: true
+    healthcheck:
+      # -h 로 TCP 를 본다. 초기화 스크립트가 도는 동안 임시 서버는 소켓으로만 받아, -h 없이 보면 초기화 전에 준비됐다고 나온다
+      test: ['CMD-SHELL', 'pg_isready -h 127.0.0.1 -U "$$POSTGRES_USER" -d "$$POSTGRES_DB"']
+      interval: 2s
+      timeout: 3s
+      retries: 30
     ports:
-      # 호스트 포트를 고정하지 않아 다른 프로젝트의 5432 와 충돌하지 않는다
-      - '5432'
+      # application.yml 이 이 포트로 접속해 고정한다. 5432 를 피해 다른 프로젝트 DB 와 덜 부딪히게 하고, 이 컴퓨터에서만 열어 둔다
+      - '127.0.0.1:${POSTGRES_PORT:-55432}:5432'
diff --git a/hyunsu/src/main/resources/application.yml b/hyunsu/src/main/resources/application.yml
index ed68423..10dbbf5 100644
--- a/hyunsu/src/main/resources/application.yml
+++ b/hyunsu/src/main/resources/application.yml
@@ -2,7 +2,12 @@ spring:
   application:
     name: pocket-bank
 
+  # 앱은 권한이 좁은 앱 계정, Flyway 는 테이블 소유자 계정으로 접속한다(레슨 8a ②). 원장을 고치거나 지울 권한이 앱에 없다
+  # docker compose 자동 접속 정보는 계정을 하나만 줘서 끄고(compose.yaml 의 ignore 라벨) 여기 적는다. 운영도 같은 키를 환경변수로 준다
   datasource:
+    url: jdbc:postgresql://localhost:${POSTGRES_PORT:55432}/${POSTGRES_DB}
+    username: pocketbank_app
+    password: ${POSTGRES_APP_PASSWORD}
     hikari:
       # 아래 provider_disables_autocommit 과 짝: 트랜잭션마다 setAutoCommit(false) 호출을 건너뛰고 커넥션을 늦게 잡는다
       auto-commit: false
@@ -14,6 +19,11 @@ spring:
       data-source-properties:
         options: "-c lock_timeout=3s"
 
+  flyway:
+    # url 을 비우면 위 datasource url 에 이 계정으로 따로 접속한다. 앱 커넥션 풀은 쓰지 않는다
+    user: ${POSTGRES_USER}
+    password: ${POSTGRES_PASSWORD}
+
   jpa:
     # 켜 두면 HTTP 요청이 끝날 때까지 DB 커넥션을 붙잡아, 트래픽이 몰리면 커넥션 풀이 바닥난다
     open-in-view: false
```

## 테스트 변경

| 파일 | 변경 |
|---|---|
| `TestcontainersConfiguration` | `@ServiceConnection` 제거 → `DynamicPropertyRegistrar`(앱 계정·Flyway 소유자), `CONNECT_AS_OWNER` 플래그, `ownerDataSource()` |
| `src/test/resources/application.properties` (새) | `spring.test.database.replace=none` (슬라이스 테스트가 DataSource를 내장 DB로 바꾸지 않게) |
| `TestAccounts` | `delete`·`deleteAll`이 소유자 접속으로 정리. 인자에서 `JdbcClient`·트랜잭션 매니저 제거 |
| `AccountApiTest`, `AccountControllerTest`, `AccountServiceTest`, `AccountConcurrencyTest`, `JournalCommitTest` | `TestAccounts.deleteAll(목록)`. 쓰지 않게 된 트랜잭션 매니저 필드 제거(앞 둘) |
| `JournalCommitTest` | TRUNCATE 거부 확인을 소유자 접속으로 |
| `JournalTableConstraintTest` | `@JdbcTest(properties = CONNECT_AS_OWNER)` |
| `AppDbRolePrivilegeTest` | 새 테스트: 앱 커넥션의 `current_user`가 `pocketbank_app` |
| `AccountRepositoryTest` | 주석만: DataSource 교체를 막는 설정 위치가 바뀜(`08-review-fixes-4.md`의 "`@AutoConfigureTestDatabase` 제거" 근거였던 `@ServiceConnection` 자동 인식이 이 설정으로 대체됨) |

## 검증

- **재현 → 수정:** `앱_커넥션_풀은_앱_계정으로_접속한다` 실패(`expected "pocketbank_app" but was "test"`) → 통과
- **`./gradlew check --rerun-tasks`:** 종료 코드 0, 테스트 301개 통과
- **실제 실행:** 따로 만든 compose 프로젝트(포트 55433, 임시 값, `.env`는 열지 않음)로 `bootRun` → 개설·입금·출금·이체·정지 모두 성공. `pg_stat_activity`의 앱 커넥션 10개가 모두 `pocketbank_app`, `flyway_schema_history.installed_by`는 소유자. 확인 뒤 컨테이너·볼륨 삭제
- **변이:** `JournalTableConstraintTest`에서 `CONNECT_AS_OWNER`를 빼자 10개 실패(`permission denied for table ledger_accounts` 등) → 되돌림

| 구분 | 내용 | 처리 |
|---|---|---|
| MUST FIX | 없음 | — |
| SHOULD IMPROVE | `AccountRepositoryTest` 주석이 `@ServiceConnection` 기준이라 사실과 다르다 | 설정 위치를 가리키게 고침 |
| SHOULD IMPROVE | `POSTGRES_PORT` 빈 값을 compose와 Spring이 다르게 다룬다 | `.env.example`에 `POSTGRES_PORT=55432` 값으로 |
| SHOULD IMPROVE | "계정 하나만 준다", "트리거는 소유자로 본다" 설명이 세 곳씩 겹친다 | 각 한 곳(`application.yml`, `CONNECT_AS_OWNER`)에 두고 나머지는 참조만 |
| SHOULD IMPROVE | `application.properties`의 변경 경위 주석 | 확인한 사실만 남김 |
| ALTERNATIVE | 테스트에 앱 계정용 `JdbcConnectionDetails` 빈을 직접 두면 내장 DB 교체 판단이 이를 테스트 DB로 봐 전역 설정이 필요 없을 수 있다(확인 안 함) | 지금 방식 유지. 운영 설정과 같은 키(`spring.datasource.*`)를 쓰는 쪽을 골랐다 |
| DEFER | `src/main/resources/application.properties`를 만들면 테스트 클래스패스에서 같은 이름 테스트 파일이 가린다 | 그때 다시 본다 |
| DEFER | Flyway가 소유자로 돌았는지 확인하는 테스트 없음 | 빠지면 앱 계정은 `flyway_schema_history` 권한이 없어 시작부터 실패한다 |
| KEEP | `ownerDataSource()`가 호출마다 `DriverManagerDataSource`를 만든다 | 풀이 아니라 비용이 없고, 트랜잭션 매니저와 `JdbcClient`가 같은 인스턴스를 써 `SET LOCAL`이 같은 트랜잭션에 걸린다 |

## 바뀐 파일

```
 M .env.example
 M CLAUDE.md
 M ROADMAP.md
 M compose.yaml
 M docs/changes/08a-reversal.md
 M src/main/resources/application.yml
 M src/test/java/com/pocketbank/TestAccounts.java
 M src/test/java/com/pocketbank/TestcontainersConfiguration.java
 M src/test/java/com/pocketbank/account/AccountApiTest.java
 M src/test/java/com/pocketbank/account/AppDbRolePrivilegeTest.java
 M src/test/java/com/pocketbank/account/JournalTableConstraintTest.java
 M src/test/java/com/pocketbank/account/domain/AccountConcurrencyTest.java
 M src/test/java/com/pocketbank/account/domain/AccountRepositoryTest.java
 M src/test/java/com/pocketbank/account/domain/AccountServiceTest.java
 M src/test/java/com/pocketbank/account/domain/JournalCommitTest.java
 M src/test/java/com/pocketbank/channel/api/AccountControllerTest.java
?? docs/changes/08a-reversal-3.md
?? src/test/resources/application.properties
```

## 남은 작업

③ 역분개 도메인(`status`·`reversal_of` 매핑, `reversal_of`는 `updatable = false`. 이제 앱이 앱 계정으로 돌아 빠뜨리면 `UPDATE(status)` 권한에서 바로 실패한다) → ④ 취소 서비스 → ⑤ 취소 HTTP API
