# 레슨 2 · 검토 반영 (묶음 1: 규칙 위반 3건, 묶음 2-a: 테스트 컨테이너·커밋 테스트)

- 계기: 레슨 2 ③-b까지 커밋한 뒤 검토 에이전트 4개(버그·규칙·테스트·문서)를 돌려 나온 지적 중, 코드 쪽 지적을 반영
- 검증: `./gradlew check --rerun-tasks` 종료 코드 0, 테스트 28개 통과(실패 0)
- 상태: 커밋 전 (작업 트리 diff)

---

## 1. `compose.yaml`

```diff
@@ -10,8 +10,10 @@ services:
       POSTGRES_DB: ${POSTGRES_DB:?cp .env.example .env 를 먼저 실행하세요}
       POSTGRES_USER: ${POSTGRES_USER:?cp .env.example .env 를 먼저 실행하세요}
       POSTGRES_PASSWORD: ${POSTGRES_PASSWORD:?cp .env.example .env 를 먼저 실행하세요}
-      # DB 서버 시간대도 UTC로 명시: now() 결과가 서버 설정에 따라 달라지지 않게
+      # TZ: DB 를 처음 만들 때(initdb) 서버 설정 파일의 timezone 으로 들어간다. now()::date 같은 결과가 서버 설정에 따라 달라지지 않게
+      #     주의: 이미 만들어진 DB 데이터(볼륨)에는 적용되지 않는다. 바꾸려면 볼륨을 지우고 다시 만든다
       TZ: UTC
+      # PGTZ: 컨테이너 안 psql 세션의 시간대. 앱(JDBC)은 이 값이 아니라 JVM 시간대를 쓴다
       PGTZ: UTC
     ports:
       # 호스트 포트를 고정하지 않는다 (임의 포트). 다른 프로젝트의 5432 와 충돌하지 않는다
```

**왜:** 설정은 그대로이고 주석만 바꿨다. 컨테이너를 직접 띄워 서버 설정 파일을 열어 보니 `TZ`는 DB를 처음 만들 때(initdb) 서버 설정 파일의 timezone으로 들어가고, `PGTZ`는 psql 세션에만 쓰인다. 원래 주석이 둘을 뭉뚱그려 설명해서 사실대로 고쳤다.

확인 결과: 환경 변수 없이 띄우면 `timezone = UTC`, `TZ=Asia/Seoul`로 띄우면 `timezone = 'Asia/Seoul'`이 설정 파일에 적힌다.

## 2. `src/main/java/com/pocketbank/health/api/HealthController.java`

```diff
@@ -1,5 +1,6 @@
 package com.pocketbank.health.api;
 
+import java.time.Clock;
 import java.time.Instant;
 import org.springframework.web.bind.annotation.GetMapping;
 import org.springframework.web.bind.annotation.RestController;
@@ -8,11 +9,20 @@ import org.springframework.web.bind.annotation.RestController;
 @RestController // 반환값을 JSON 으로 바꿔 응답 본문에 쓴다
 class HealthController { // public 이 아니다: 다른 패키지에서 직접 쓸 일이 없는 클래스는 감춘다 (스킬 규칙)
 
+    // 현재 시각은 주입받은 Clock 으로 얻는다 (java-clock-inject 규칙)
+    // Instant.now() 를 직접 부르면 테스트에서 시각을 고정할 수 없고, 계정계 서비스와 시각을 얻는 방식이 달라진다
+    private final Clock clock;
+
+    // 생성자 주입: 생성자가 하나라 스프링이 자동으로 Clock 빈(shared.ClockConfig)을 넣어 준다
+    HealthController(Clock clock) {
+        this.clock = clock;
+    }
+
     @GetMapping("/api/health") // GET /api/health 요청을 이 메서드가 받는다
     HealthResponse health() {
         // Instant: 시간대 없는 UTC 시각. JSON 으로 "2026-11-17T01:00:00Z" 처럼 Z(=UTC 오프셋)가 붙어 나간다.
         // LocalDateTime 을 쓰면 오프셋 없이 나가서, 클라이언트가 KST 인지 UTC 인지 알 수 없다
-        return new HealthResponse("UP", Instant.now());
+        return new HealthResponse("UP", Instant.now(clock));
     }
 
     // 응답 DTO. record: 필드·생성자·getter·equals 를 자동으로 만든 불변 객체
```

**왜:** `java-clock-inject` 규칙 위반을 고쳤다. 운영 코드에서 `Clock` 없이 현재 시각을 직접 부르던 곳은 여기 하나였다. 이제 계좌 서비스와 같은 방식(`Instant.now(clock)`)으로 시각을 얻는다. `Clock`은 JDK 타입이라 `shared` 모듈에 대한 의존으로 잡히지 않고, `ModularityTest`도 통과한다.

## 3. `src/test/java/com/pocketbank/TestcontainersConfiguration.java`

```diff
@@ -11,10 +11,27 @@ import org.testcontainers.utility.DockerImageName;
 @TestConfiguration(proxyBeanMethods = false)
 public class TestcontainersConfiguration {
 
+    // 컨테이너를 static 필드 하나로 둔다: 테스트 전체(JVM 하나)에서 컨테이너가 딱 하나만 만들어진다
+    // 안 하면: 테스트 클래스마다 설정 조합이 다르면 스프링이 컨텍스트를 따로 만들고, 그때마다 @Bean 이 새 컨테이너를 띄운다
+    //         (이 프로젝트에서 실제로 4개가 떴다. 느리고, 테스트가 끝날 때까지 4개가 모두 메모리를 차지한다)
+    // 공유해서 생긴 제약 두 가지:
+    //   1) 테스트에 @DirtiesContext 를 쓰지 않는다. 컨텍스트 하나가 닫히면 스프링이 이 컨테이너를 멈추고(close),
+    //      아직 살아 있는 다른 컨텍스트들은 멈춘 DB 를 가리키게 되어 테스트 순서에 따라 실패한다
+    //   2) 데이터를 실제로 커밋하는 테스트는 끝날 때 직접 지운다. 안 지우면 다음 테스트 클래스에 데이터가 남는다
+    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer(DockerImageName.parse("postgres:18-alpine"))
+            // TZ: DB 를 처음 만들 때(initdb) 이 값이 서버 설정 파일(postgresql.conf)의 timezone 으로 들어간다
+            //     (확인: TZ=Asia/Seoul 로 띄우면 설정 파일에 timezone = 'Asia/Seoul' 이 적힌다)
+            //     안 하면: 서버 기본 시간대가 이미지 기본값에 달려서, DB 시간대에 기대는 SQL(now()::date 등) 결과가 바뀔 수 있다
+            .withEnv("TZ", "UTC")
+            // PGTZ: psql 같은 libpq 클라이언트의 세션 시간대. 앱(JDBC)은 읽지 않고 JVM 시간대(-Duser.timezone=UTC)를 쓴다
+            //       컨테이너 안에서 psql 로 확인할 때도 UTC 로 보이게 compose.yaml 과 맞춰 둔다
+            .withEnv("PGTZ", "UTC");
+
     @Bean
     @ServiceConnection // 컨테이너의 임의 포트·계정을 읽어 DataSource 에 자동 연결. 접속 설정을 손으로 적지 않는다
     PostgreSQLContainer postgresContainer() {
+        // 컨텍스트가 몇 개든 같은 컨테이너를 돌려준다. 이미 떠 있으면 스프링이 다시 시작하지 않는다
         // compose.yaml 과 같은 이미지: 로컬 실행과 테스트가 같은 DB 버전에서 돈다
-        return new PostgreSQLContainer(DockerImageName.parse("postgres:18-alpine"));
+        return POSTGRES;
     }
 }
```

**왜:** 두 가지를 바꿨다.

- 시간대(묶음 1): CLAUDE.md의 "DB 컨테이너 모두 UTC" 규칙에서 테스트 컨테이너만 빠져 있어서 `TZ`·`PGTZ`를 추가했다.
- 컨테이너 공유(묶음 2-a): 테스트 클래스마다 설정 조합이 달라 Spring 컨텍스트가 4개 만들어지고, 그때마다 컨테이너도 새로 떴다. 컨테이너를 static 필드 하나로 두고 모든 컨텍스트가 같이 쓰게 했다. `./gradlew test --rerun-tasks --info` 로그의 `Creating container for image: postgres` 횟수가 4회에서 1회로 줄었다.

공유하면서 생긴 제약(컨텍스트 하나가 닫히면 Spring이 공유 컨테이너를 멈춘다 → `@DirtiesContext` 금지, 커밋하는 테스트는 직접 정리)을 주석에 남겼다. 이 제약은 검토 에이전트가 Spring Boot 소스(`TestcontainersLifecycleBeanPostProcessor`)를 읽고 짚은 것이고, 실제로 재현하지는 않았다.

## 4. `src/test/java/com/pocketbank/account/AccountTableConstraintTest.java`

```diff
@@ -57,12 +57,12 @@ class AccountTableConstraintTest {
     void 잔액을_지정하지_않으면_0으로_저장된다() {
         // balance 컬럼을 빼고 넣는다 → DB 기본값(default 0)이 들어가는지 확인
         jdbcClient
-                .sql("insert into accounts (account_number, owner_name, status, opened_at)"
-                        + " values ('T-0000000004', '홍길동', 'ACTIVE', now())")
+                .sql("INSERT INTO accounts (account_number, owner_name, status, opened_at)"
+                        + " VALUES ('T-0000000004', '홍길동', 'ACTIVE', now())")
                 .update();
 
         BigDecimal balance = jdbcClient
-                .sql("select balance from accounts where account_number = 'T-0000000004'")
+                .sql("SELECT balance FROM accounts WHERE account_number = 'T-0000000004'")
                 .query(BigDecimal.class) // numeric → BigDecimal 로 읽는다 (double 로 읽으면 금액 오차 가능)
                 .single();
         assertThat(balance)
@@ -72,10 +72,10 @@ class AccountTableConstraintTest {
     // 계좌 한 행을 SQL 로 넣는다. 테스트마다 바꾸는 값(계좌번호·잔액·상태)만 파라미터로 받는다
     private void insertAccount(String accountNumber, String balance, String status) {
         jdbcClient
-                .sql("insert into accounts (account_number, owner_name, balance, status, opened_at)"
-                        // cast: 파라미터가 문자열이라 numeric 으로 바꿔 줘야 한다 (안 하면 "numeric 컬럼에 varchar" 타입 오류)
+                .sql("INSERT INTO accounts (account_number, owner_name, balance, status, opened_at)"
+                        // CAST: 파라미터가 문자열이라 numeric 으로 바꿔 줘야 한다 (안 하면 "numeric 컬럼에 varchar" 타입 오류)
                         // 금액을 문자열로 넘기는 이유: double 을 거치지 않고 정확한 10진수 그대로 전달하려고
-                        + " values (:no, '홍길동', cast(:balance as numeric), :status, now())")
+                        + " VALUES (:no, '홍길동', CAST(:balance AS NUMERIC), :status, now())")
                 .param("no", accountNumber)
                 .param("balance", balance)
                 .param("status", status)
```

**왜:** CLAUDE.md의 "SQL 키워드는 대문자" 규칙 위반을 고쳤다. 마이그레이션과 리포지토리는 이미 대문자였고 이 테스트만 소문자였다. `now()`는 키워드가 아니라 함수라서 그대로 뒀다. 주석의 `cast`도 코드에 맞춰 `CAST`로 바꿨다.

## 5. `src/test/java/com/pocketbank/account/domain/AccountServiceTest.java`

```diff
@@ -15,6 +15,8 @@ import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabas
 import org.springframework.boot.test.context.TestConfiguration;
 import org.springframework.context.annotation.Bean;
 import org.springframework.context.annotation.Import;
+import org.springframework.transaction.annotation.Propagation;
+import org.springframework.transaction.annotation.Transactional;
 
 // 계좌 개설 서비스를 실제 PostgreSQL 에 붙여 검증한다: 번호 발급 → 엔티티 생성 → 저장
 // @DataJpaTest 는 JPA 관련 빈만 띄우므로, 서비스(AccountService)와 고정 시각 Clock 은 @Import 로 직접 넣는다
@@ -47,6 +49,24 @@ class AccountServiceTest {
     @Autowired
     EntityManager entityManager; // 1차 캐시를 비워 DB 에서 다시 읽게 할 때 쓴다
 
+    @Test
+    @Transactional(propagation = Propagation.NOT_SUPPORTED) // 테스트가 여는 큰 트랜잭션을 끈다: 운영처럼 서비스가 스스로 트랜잭션을 열고 커밋한다
+    void 트랜잭션_밖에서_개설하면_DB에_커밋되어_다른_조회에서도_보인다() {
+        // 다른 테스트들은 @DataJpaTest 가 감싼 트랜잭션 안에서 돌아서, 서비스의 트랜잭션 설정이 틀려도(예: readOnly) 통과한다
+        // 이 테스트는 그 감싸기를 끄고 서비스를 부른다 → 서비스 트랜잭션이 읽기 전용이 아니라 쓰기·커밋이 되는지 확인한다
+        //   (확인: 서비스를 readOnly = true 로 바꾸면 "cannot execute nextval() in a read-only transaction" 으로 실패한다)
+        // 한계: @Transactional 을 아예 지우면 이 테스트도 통과한다(직접 실행해 확인). save() 가 자기 트랜잭션으로 커밋하기 때문이다
+        //   여러 저장을 한 트랜잭션으로 묶어야 하는 단계(입금 + 원장)에서 "중간 실패 시 전부 롤백" 테스트로 따로 잡는다
+        String accountNumber = accountService.open("박영희").getAccountNumber();
+        try {
+            // 서비스와 다른 트랜잭션(다른 DB 세션)에서 조회한다. 커밋이 안 됐으면 여기서 찾지 못한다
+            assertThat(accountRepository.findByAccountNumber(accountNumber)).isPresent();
+        } finally {
+            // 진짜로 커밋된 데이터라 롤백되지 않는다. 지우지 않으면 같은 컨테이너를 쓰는 다른 테스트에 남는다
+            accountRepository.findByAccountNumber(accountNumber).ifPresent(accountRepository::delete);
+        }
+    }
+
     @Test
     void 계좌를_개설하면_발급한_계좌번호로_저장된다() {
         AccountEntity opened = accountService.open("홍길동");
```

**왜:** 기존 서비스 테스트는 `@DataJpaTest`가 감싼 트랜잭션 안에서 돌아서, 서비스의 트랜잭션 설정이 틀려도 알아채지 못했다. 감싸기를 끄고(`NOT_SUPPORTED`) 운영처럼 서비스를 부른 뒤 다른 세션에서 계좌가 보이는지 확인하는 테스트를 추가했다.

직접 실행해서 확인한 것:

- 서비스를 `@Transactional(readOnly = true)`로 잘못 바꾸면 기존 4개는 통과하고 이 테스트만 `cannot execute nextval() in a read-only transaction`으로 실패한다 → 이 테스트가 잡는 실수
- `@Transactional`을 아예 지우면 이 테스트도 통과한다. `save()`가 자기 트랜잭션으로 커밋하기 때문이다 → 이 테스트의 한계. 주석에 그대로 적었고, "중간 실패 시 전부 롤백"은 입금 + 원장 레슨에서 따로 테스트한다

실험하느라 잠깐 바꾼 `AccountService.java`는 원래대로 되돌렸다(diff 없음).

---

## 검증

- `./gradlew check --rerun-tasks` 종료 코드 0, 테스트 28개 통과
- 서브 에이전트 검증
  - 묶음 1: "`TZ` 환경 변수는 효과가 없다"는 지적 → 서버 설정 파일을 직접 열어 확인한 결과 틀린 결론. 주석만 사실대로 수정
  - 묶음 2-a: 커밋 테스트 주석이 실제보다 넓게 쓰여 있다는 지적 → `@Transactional` 제거 실험으로 확인 후 수정. 공유 컨테이너 수명 제약 주석 추가

## 바뀐 파일

```
 M compose.yaml
 M src/main/java/com/pocketbank/health/api/HealthController.java
 M src/test/java/com/pocketbank/TestcontainersConfiguration.java
 M src/test/java/com/pocketbank/account/AccountTableConstraintTest.java
 M src/test/java/com/pocketbank/account/domain/AccountServiceTest.java
```

## 남은 작업

- 묶음 2-b: 이모지·전각 공백 이름 테스트, 헬스 체크 시각 검사 강화, `allowEmptyShould` 정리, jacoco 제외 주석 수정
- 묶음 3: 문서·ROADMAP 정리
