# 레슨 21b · 정산 파일 대사 2단계 — 대외계 Spring Batch 대사 작업

- 상태: 푸시
- 범위: interbank-service 한 모듈. 1단계(가짜 상대 은행의 정산 파일)는 푸시함. compose·시스템 테스트 연결은 3단계

## 문제

송금 건마다 하는 조회로는 하루치를 묶어 봐야 보이는 차이를 못 잡는다.

- 우리는 FAILED·UNKNOWN으로 두었는데, 상대 은행은 그 송금을 완료했다
- 둘 다 완료인데 금액이 다르다
- 우리는 SUCCEEDED인데, 상대 은행 정산에는 없다
- 상대 은행 정산에는 있는데, 우리 송금 건에는 없다

재현: `SettlementReconciliationTest`의 첫 테스트(네 종류 불일치 5건 + 정상 1건 + 날짜 경계 2건). 대사 작업이 없을 때는 불일치가 어디에도 기록되지 않고 알림도 없다. 작업 클래스가 없어 컴파일부터 실패했다. 작업을 만든 뒤 통과한다.

## 결정

사용자가 정한 것:

- 불일치 처리: **기록·알림만**. 돈은 움직이지 않는다
- 구현 방식: **Spring Batch**

이번 단계에서 직접 정한 것:

| 항목 | 정한 것 | 이유 |
|---|---|---|
| 작업 구성 | 받기·검사(tasklet) → 줄 싣기(청크 500) → 비교(tasklet, SQL) | 파일 검사를 먼저 끝내야 깨진 파일을 한 줄도 싣지 않는다. 비교는 양쪽 전체를 맞대야 해서 한 SQL이 가장 단순하다 |
| 작업 인스턴스 | 정산일(`settlementDate`) 하나가 식별 파라미터 | 같은 정산일은 한 번만 끝난다. 실패한 정산일은 같은 파라미터로 다시 시작하면 실패한 단계부터 잇는다 |
| 실행 시각 | 01:30~23:30 매시 30분, 최근 7일 중 끝나지 않은 정산일을 오래된 날부터 | 매시 돌아도 끝난 날은 Batch가 거절한다. 파일이 늦거나 깨졌으면 다음 시각에 다시 받는다. 하루 넘게 멈춰도 7일 안이면 다시 돈다. 01:30부터인 이유는 자정 직전 송금이 복구 작업으로 닫힐 시간을 주려는 것(그 전에 비교하면 우리 쪽 미확정을 불일치로 알린다) |
| 정산일 기준 | 요청 시각을 한국 날짜로 자른 날 | 상대 은행 규격(1단계)과 같은 기준이다 |
| 받기 단계 트랜잭션 | `ResourcelessTransactionManager` | 상대 은행 응답을 기다리는 동안 DB 커넥션을 쥐지 않는다(`tx-no-external-call`) |
| 받기 단계 재실행 | 다시 돌 때마다 다시 받는다 | 받은 파일은 임시 폴더라 재시작이나 다른 인스턴스에서는 없다 |
| 다시 받은 파일 | 비교 전에 실린 줄의 건수·합계를 꼬리와 대조 | 싣기는 실린 줄 다음부터 잇는데 받기는 매번 새로 한다. 상대가 그 사이 파일을 다시 내면 앞 파일 줄과 섞인다. 섞였으면 비교하지 않고 실패로 알린다 |
| 알림 시점 | 작업이 완료된 뒤 실행기에서 | 비교 단계 안에서 알리면 커밋이 실패해도 알림이 나간다 |
| 작업 실행 기록 | 대외계 DB, Flyway V3 | 스키마는 Flyway로만. Boot의 스키마 자동 생성(`spring.batch.jdbc.initialize-schema`)은 쓰지 않는다 |
| 비교 SQL | `JdbcClient` | 대사 표는 엔티티가 없고, 양쪽 전체 비교(FULL OUTER JOIN)라 QueryDSL로 쓰기 어렵다 |

대안:

| 방법 | 장점 | 단점 | 이번 |
|---|---|---|---|
| **Spring Batch(파일 → 표 → SQL 비교)** | 정산일마다 실행 기록이 남는다. 같은 날 중복 실행을 막는다. 실패한 단계·청크부터 잇는다 | 메타 표 6개와 의존성이 는다. 작업 구성 코드가 길다 | 선택 |
| `@Scheduled` + 직접 루프(스트림 비교) | 코드가 짧다 | 재시작 지점, 실행 이력, 중복 실행 막기를 직접 만들어야 한다 | 보류 |
| 파일을 메모리에 올려 Java로 비교 | DB 표가 필요 없다 | 하루치가 커지면 메모리에 다 못 올린다. 기록은 따로 남겨야 한다 | 제외 |
| 잘못된 줄은 건너뛰기(skip policy) | 나머지 줄은 대사한다 | 정산 파일이 틀리면 대사 결과 전체를 믿을 수 없다. 빠진 줄이 가짜 불일치가 된다 | 제외 |

## Spring Batch 6에서 확인한 것 (jar·테스트로 확인)

- Boot 4.1.2 = Spring Batch 6.0.6이다. 실행 기록을 DB에 두는 자동 설정은 `spring-boot-starter-batch-jdbc`에 있다(`spring-boot-batch-jdbc`). `starter-batch`만 쓸 때의 기록 방식은 확인 안 함
- 패키지가 바뀌었다: `org.springframework.batch.core.job.Job`, `...core.step.Step`, `...batch.infrastructure.item.*`. 시작은 `JobLauncher` 대신 `JobOperator.start(job, parameters)`
- 청크 단계는 `new StepBuilder(name, repo).chunk(size).transactionManager(tm)`(`ChunkOrientedStepBuilder`)로 만든다
- `spring.batch.job.enabled` 기본값은 true다. 그대로 두면 앱이 뜰 때 정산일 없이 작업이 돈다
- 테스트에서 발견: 이 서비스 커넥션은 자동 커밋이 꺼져 있다(`auto-commit: false`). 트랜잭션 없이 `JdbcClient`로 넣은 행은 커넥션을 돌려줄 때 롤백된다. 테스트 데이터는 `TransactionTemplate` 안에서 넣는다

## 운영 코드·설정 (git diff 그대로, 테스트 코드 제외)

### `interbank-service/build.gradle.kts`

**왜:** Spring Batch와 작업 실행 기록(JDBC) 스타터. 테스트 스타터도 같이 넣었다.

```diff
diff --git a/hyunsu/interbank-service/build.gradle.kts b/hyunsu/interbank-service/build.gradle.kts
index 2c6e5ac..1b019c5 100644
--- a/hyunsu/interbank-service/build.gradle.kts
+++ b/hyunsu/interbank-service/build.gradle.kts
@@ -7,10 +7,13 @@ dependencies {
     implementation("org.springframework.boot:spring-boot-starter-data-jpa")
     implementation("org.springframework.boot:spring-boot-starter-flyway")
     implementation("org.flywaydb:flyway-database-postgresql")
+    // 정산 파일 대사. 작업 실행 기록(JobRepository)을 이 서비스 DB 에 둔다
+    implementation("org.springframework.boot:spring-boot-starter-batch-jdbc")
     developmentOnly("org.springframework.boot:spring-boot-docker-compose")
     runtimeOnly("org.postgresql:postgresql")
     testImplementation("org.springframework.boot:spring-boot-starter-data-jpa-test")
     testImplementation("org.springframework.boot:spring-boot-starter-flyway-test")
+    testImplementation("org.springframework.boot:spring-boot-starter-batch-jdbc-test")
     testImplementation("org.springframework.boot:spring-boot-testcontainers")
     testImplementation("org.testcontainers:testcontainers-postgresql")
     // 상대 은행·계정계 HTTP 를 흉내 낸다(지연·실패·끊김). standalone 은 Jetty 등을 감춰 Boot 의존성과 섞이지 않는다
```

### `V3__create_batch_metadata.sql` (새로)

**왜:** Batch가 작업·단계 실행 기록을 남기는 표. Boot의 스키마 자동 생성 대신 Flyway로 만든다(스키마는 Flyway로만). 6.0.6 스크립트와 같은 열을 이 프로젝트 SQL 표기로 옮겼다. 앱 계정은 쓰고 고치기만 하고 지우지 못한다.

```diff
diff --git a/interbank-service/src/main/resources/db/migration/V3__create_batch_metadata.sql b/interbank-service/src/main/resources/db/migration/V3__create_batch_metadata.sql
new file mode 100644
index 0000000..af6702e
--- /dev/null
+++ b/interbank-service/src/main/resources/db/migration/V3__create_batch_metadata.sql
@@ -0,0 +1,88 @@
+-- Spring Batch 작업 실행 기록(JobRepository). spring-batch-core 6.0.6 의 schema-postgresql.sql 과 같은 열이다
+-- 함정: Batch 를 올리면 이 스크립트가 바뀌었는지 비교해 새 마이그레이션으로 따라간다. 이 파일은 고치지 않는다
+-- 작업 인스턴스 = 작업 이름 + 식별 파라미터(정산일). 같은 정산일 작업은 한 번만 끝난다(uq_batch_job_instance)
+CREATE TABLE batch_job_instance (
+    job_instance_id BIGINT       NOT NULL PRIMARY KEY,
+    version         BIGINT,
+    job_name        VARCHAR(100) NOT NULL,
+    job_key         VARCHAR(32)  NOT NULL,
+    CONSTRAINT uq_batch_job_instance UNIQUE (job_name, job_key)
+);
+
+CREATE TABLE batch_job_execution (
+    job_execution_id BIGINT        NOT NULL PRIMARY KEY,
+    version          BIGINT,
+    job_instance_id  BIGINT        NOT NULL,
+    create_time      TIMESTAMP     NOT NULL,
+    start_time       TIMESTAMP DEFAULT NULL,
+    end_time         TIMESTAMP DEFAULT NULL,
+    status           VARCHAR(10),
+    exit_code        VARCHAR(2500),
+    exit_message     VARCHAR(2500),
+    last_updated     TIMESTAMP,
+    CONSTRAINT fk_batch_job_execution_instance FOREIGN KEY (job_instance_id)
+        REFERENCES batch_job_instance (job_instance_id)
+);
+
+CREATE TABLE batch_job_execution_params (
+    job_execution_id BIGINT        NOT NULL,
+    parameter_name   VARCHAR(100)  NOT NULL,
+    parameter_type   VARCHAR(100)  NOT NULL,
+    parameter_value  VARCHAR(2500),
+    identifying      CHAR(1)       NOT NULL,
+    CONSTRAINT fk_batch_job_execution_params_execution FOREIGN KEY (job_execution_id)
+        REFERENCES batch_job_execution (job_execution_id)
+);
+
+CREATE TABLE batch_step_execution (
+    step_execution_id  BIGINT        NOT NULL PRIMARY KEY,
+    version            BIGINT        NOT NULL,
+    step_name          VARCHAR(100)  NOT NULL,
+    job_execution_id   BIGINT        NOT NULL,
+    create_time        TIMESTAMP     NOT NULL,
+    start_time         TIMESTAMP DEFAULT NULL,
+    end_time           TIMESTAMP DEFAULT NULL,
+    status             VARCHAR(10),
+    commit_count       BIGINT,
+    read_count         BIGINT,
+    filter_count       BIGINT,
+    write_count        BIGINT,
+    read_skip_count    BIGINT,
+    write_skip_count   BIGINT,
+    process_skip_count BIGINT,
+    rollback_count     BIGINT,
+    exit_code          VARCHAR(2500),
+    exit_message       VARCHAR(2500),
+    last_updated       TIMESTAMP,
+    CONSTRAINT fk_batch_step_execution_job_execution FOREIGN KEY (job_execution_id)
+        REFERENCES batch_job_execution (job_execution_id)
+);
+
+-- 단계가 어디까지 했는지(읽은 줄 수 등). 실패한 작업을 다시 돌리면 여기서 이어 간다
+CREATE TABLE batch_step_execution_context (
+    step_execution_id  BIGINT        NOT NULL PRIMARY KEY,
+    short_context      VARCHAR(2500) NOT NULL,
+    serialized_context TEXT,
+    CONSTRAINT fk_batch_step_execution_context_step FOREIGN KEY (step_execution_id)
+        REFERENCES batch_step_execution (step_execution_id)
+);
+
+CREATE TABLE batch_job_execution_context (
+    job_execution_id   BIGINT        NOT NULL PRIMARY KEY,
+    short_context      VARCHAR(2500) NOT NULL,
+    serialized_context TEXT,
+    CONSTRAINT fk_batch_job_execution_context_execution FOREIGN KEY (job_execution_id)
+        REFERENCES batch_job_execution (job_execution_id)
+);
+
+CREATE SEQUENCE batch_step_execution_seq MAXVALUE 9223372036854775807 NO CYCLE;
+CREATE SEQUENCE batch_job_execution_seq MAXVALUE 9223372036854775807 NO CYCLE;
+CREATE SEQUENCE batch_job_instance_seq MAXVALUE 9223372036854775807 NO CYCLE;
+
+-- 앱 계정은 실행 기록을 쓰고 고친다. 지우지 않는다(실행 이력은 남긴다)
+GRANT SELECT, INSERT, UPDATE ON
+    batch_job_instance, batch_job_execution, batch_job_execution_params,
+    batch_step_execution, batch_step_execution_context, batch_job_execution_context
+    TO pocketbank_interbank_app;
+GRANT USAGE, SELECT ON batch_step_execution_seq, batch_job_execution_seq, batch_job_instance_seq
+    TO pocketbank_interbank_app;
```

### `V4__create_settlement_reconciliation.sql` (새로)

**왜:** 정산 줄과 불일치 기록. 불일치는 종류 4가지이고 정산일·요청 번호마다 하나다. 앱 계정은 넣고 읽기만 한다(대사 기록은 쌓기만).

```diff
diff --git a/interbank-service/src/main/resources/db/migration/V4__create_settlement_reconciliation.sql b/interbank-service/src/main/resources/db/migration/V4__create_settlement_reconciliation.sql
new file mode 100644
index 0000000..bc56d73
--- /dev/null
+++ b/interbank-service/src/main/resources/db/migration/V4__create_settlement_reconciliation.sql
@@ -0,0 +1,30 @@
+-- 상대 은행 정산 파일에 실린 완료 송금 한 줄. 정산일 작업이 파일을 검사한 뒤 싣는다
+CREATE TABLE settlement_lines (
+    settlement_date DATE           NOT NULL,
+    request_id      UUID           NOT NULL,
+    amount          NUMERIC(19, 0) NOT NULL,
+    CONSTRAINT pk_settlement_lines PRIMARY KEY (settlement_date, request_id),
+    CONSTRAINT ck_settlement_lines_amount_positive CHECK (amount > 0)
+);
+
+-- 정산 파일과 우리 송금 건이 다른 것. 기록과 알림만 하고 돈은 움직이지 않는다. 사람이 확인한다
+-- MISSING_IN_BANK: 우리는 SUCCEEDED 인데 파일에 없다
+-- NOT_IN_OURS: 파일에 있는데 그날 우리 송금 건에 없다
+-- NOT_SUCCEEDED_IN_OURS: 파일에 있는데 우리는 SUCCEEDED 가 아니다(our_status)
+-- AMOUNT_DIFFERS: 둘 다 완료인데 금액이 다르다
+CREATE TABLE settlement_mismatches (
+    id              BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
+    settlement_date DATE           NOT NULL,
+    request_id      UUID           NOT NULL,
+    kind            VARCHAR(30)    NOT NULL,
+    our_status      VARCHAR(20),
+    our_amount      NUMERIC(19, 0),
+    bank_amount     NUMERIC(19, 0),
+    detected_at     TIMESTAMPTZ    NOT NULL,
+    CONSTRAINT uq_settlement_mismatches UNIQUE (settlement_date, request_id),
+    CONSTRAINT ck_settlement_mismatches_kind
+        CHECK (kind IN ('MISSING_IN_BANK', 'NOT_IN_OURS', 'NOT_SUCCEEDED_IN_OURS', 'AMOUNT_DIFFERS'))
+);
+
+-- 대사 기록은 쌓기만 한다
+GRANT SELECT, INSERT ON settlement_lines, settlement_mismatches TO pocketbank_interbank_app;
```

### `external/ExternalBankApi.java`

**왜:** 대외계 정문에 정산 파일 내려받기를 더했다. 송금·조회와 달리 실패하면 예외를 던진다. 배치 단계가 실패로 남아야 다음 회차가 다시 받는다.

```diff
diff --git a/hyunsu/interbank-service/src/main/java/com/pocketbank/external/ExternalBankApi.java b/hyunsu/interbank-service/src/main/java/com/pocketbank/external/ExternalBankApi.java
index a45f412..8767643 100644
--- a/hyunsu/interbank-service/src/main/java/com/pocketbank/external/ExternalBankApi.java
+++ b/hyunsu/interbank-service/src/main/java/com/pocketbank/external/ExternalBankApi.java
@@ -1,10 +1,15 @@
 package com.pocketbank.external;
 
+import java.io.InputStream;
 import java.math.BigDecimal;
 import java.net.ConnectException;
 import java.net.http.HttpClient;
 import java.net.http.HttpConnectTimeoutException;
+import java.nio.file.Files;
+import java.nio.file.Path;
+import java.nio.file.StandardCopyOption;
 import java.time.Instant;
+import java.time.LocalDate;
 import java.util.UUID;
 import org.slf4j.Logger;
 import org.slf4j.LoggerFactory;
@@ -104,6 +109,22 @@ public class ExternalBankApi {
         }
     }
 
+    // 상대 은행의 그날 정산 파일을 target 에 내려받는다. 아직 없거나(404) 받지 못하면 예외를 던진다
+    // 함정: 받다가 끊긴 파일도 target 에 남는다. 꼬리(건수·합계)를 검사하기 전에는 쓰지 않는다
+    public void downloadSettlementFile(LocalDate date, Path target) {
+        restClient.get().uri("/settlements/{date}", date).exchange((request, response) -> {
+            if (!response.getStatusCode().is2xxSuccessful()) {
+                throw new IllegalStateException("settlement file unavailable status="
+                        + response.getStatusCode().value());
+            }
+            try (InputStream body = response.getBody()) {
+                Files.copy(body, target, StandardCopyOption.REPLACE_EXISTING);
+            }
+            return null;
+        });
+        log.info("settlement file downloaded date={}", date);
+    }
+
     private static boolean isBankNotFound(HttpClientErrorException.NotFound e) {
         try {
             BankResponse body = e.getResponseBodyAs(BankResponse.class);
```

### `transfer/package-info.java`

**왜:** 송금 모듈 설명에 정산 대사를 더했다. "트랜잭션을 열지 않는다"는 송금 흐름에만 맞는 말이라 범위를 좁혔다(대사 작업의 싣기·비교 단계는 트랜잭션을 연다).

```diff
diff --git a/hyunsu/interbank-service/src/main/java/com/pocketbank/transfer/package-info.java b/hyunsu/interbank-service/src/main/java/com/pocketbank/transfer/package-info.java
index 28aab62..5c9acfa 100644
--- a/hyunsu/interbank-service/src/main/java/com/pocketbank/transfer/package-info.java
+++ b/hyunsu/interbank-service/src/main/java/com/pocketbank/transfer/package-info.java
@@ -3,7 +3,8 @@
  *
  * <ul>
  *   <li>송금 건(상태·멱등키)은 이 서비스의 DB 에만 있다. 돈(잔액·보류)은 계정계에만 있다. 둘은 보류 번호 = 송금 건 번호로 잇는다
- *   <li>트랜잭션을 열지 않는다. 송금 건은 짧은 트랜잭션으로 따로 커밋하고, 계정계·상대 은행은 그 사이 트랜잭션 밖에서 부른다
+ *   <li>송금 흐름은 트랜잭션을 열지 않는다. 송금 건은 짧은 트랜잭션으로 따로 커밋하고, 계정계·상대 은행은 그 사이 트랜잭션 밖에서 부른다
+ *   <li>정산 대사: 상대 은행의 하루치 정산 파일을 이 서비스의 송금 건과 맞춰 다른 것을 기록·알린다(Spring Batch)
  * </ul>
  */
 @ApplicationModule(
```

### `transfer/InterbankAlerts.java`

**왜:** 불일치(ERROR, 건수만)와 작업 실패(WARNING) 알림. 어느 송금인지는 표와 로그(요청 번호)에 있다.

```diff
diff --git a/hyunsu/interbank-service/src/main/java/com/pocketbank/transfer/InterbankAlerts.java b/hyunsu/interbank-service/src/main/java/com/pocketbank/transfer/InterbankAlerts.java
index c00055a..ab79126 100644
--- a/hyunsu/interbank-service/src/main/java/com/pocketbank/transfer/InterbankAlerts.java
+++ b/hyunsu/interbank-service/src/main/java/com/pocketbank/transfer/InterbankAlerts.java
@@ -34,4 +34,19 @@ class InterbankAlerts {
                 "interbank-hold-mismatch",
                 Map.of("mismatchCount", String.valueOf(count)));
     }
+
+    // 정산 파일과 우리 송금 건이 다르다. 어느 건인지는 settlement_mismatches 에 있다
+    void reportSettlementMismatch(int count) {
+        errorReporter.reportAlert(
+                "settlement mismatch",
+                SentryLevel.ERROR,
+                "settlement-mismatch",
+                Map.of("mismatchCount", String.valueOf(count)));
+    }
+
+    // 정산 파일을 받지 못했거나 깨졌거나 대사 작업이 실패했다. 다음 회차가 같은 정산일을 다시 돌린다
+    void reportSettlementFailed() {
+        errorReporter.reportAlert(
+                "settlement reconciliation failed", SentryLevel.WARNING, "settlement-failed", Map.of());
+    }
 }
```

### `transfer/SettlementFile.java` (새로)

**왜:** 파일 규격 검사. 한 줄이라도 틀리면 전체를 거절한다. 일부만 싣고 대사하면 빠진 줄이 전부 "상대에 없음"으로 잘못 나온다. 꼬리 건수·합계(`Summary`)를 돌려주고, 비교 단계가 실린 줄과 대조한다. 예외 메시지에 줄 내용을 넣지 않는다(작업 실행 기록에 그대로 남는다).

```diff
diff --git a/interbank-service/src/main/java/com/pocketbank/transfer/SettlementFile.java b/interbank-service/src/main/java/com/pocketbank/transfer/SettlementFile.java
new file mode 100644
index 0000000..a164b1e
--- /dev/null
+++ b/interbank-service/src/main/java/com/pocketbank/transfer/SettlementFile.java
@@ -0,0 +1,110 @@
+package com.pocketbank.transfer;
+
+import java.io.BufferedReader;
+import java.io.IOException;
+import java.io.UncheckedIOException;
+import java.math.BigDecimal;
+import java.nio.charset.StandardCharsets;
+import java.nio.file.Files;
+import java.nio.file.Path;
+import java.time.LocalDate;
+import java.util.HashSet;
+import java.util.Set;
+import java.util.UUID;
+
+// 상대 은행 정산 파일 규격: 머리 "H,정산일" · 완료 송금 "D,요청 번호,원 단위 금액" · 꼬리 "T,건수,합계"
+final class SettlementFile {
+
+    private SettlementFile() {}
+
+    static Path path(Path workDir, LocalDate date) {
+        return workDir.resolve("settlement-" + date + ".csv");
+    }
+
+    // 함정: 한 줄이라도 틀리면 파일 전체를 거절한다. 일부만 싣고 대사하면 빠진 줄이 전부 "상대에 없음"이 된다
+    // 예외 메시지에는 줄 번호만 둔다. 줄 내용은 작업 실행 기록(exit_message)에 그대로 남는다
+    static Summary verify(Path file, LocalDate date) {
+        try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
+            if (!("H," + date).equals(reader.readLine())) {
+                throw invalid(1, "header");
+            }
+            Set<UUID> requestIds = new HashSet<>();
+            long count = 0;
+            BigDecimal total = BigDecimal.ZERO;
+            int number = 1;
+            for (String line = reader.readLine(); line != null; line = reader.readLine()) {
+                number++;
+                String[] fields = line.split(",", -1);
+                if (fields.length == 3 && fields[0].equals("T")) {
+                    if (reader.readLine() != null) {
+                        throw invalid(number + 1, "line after trailer");
+                    }
+                    if (!fields[1].equals(String.valueOf(count))
+                            || parseAmount(fields[2], number).compareTo(total) != 0) {
+                        throw invalid(number, "trailer count or total");
+                    }
+                    return new Summary(count, total);
+                }
+                SettlementLine data = parse(fields, date, number);
+                if (!requestIds.add(data.requestId())) {
+                    throw invalid(number, "duplicate request id");
+                }
+                count++;
+                total = total.add(data.amount());
+            }
+            throw invalid(number, "missing trailer");
+        } catch (IOException e) {
+            throw new UncheckedIOException(e);
+        }
+    }
+
+    // 검사한 파일의 한 줄. 머리·꼬리는 null(싣지 않음)
+    static SettlementLine dataLine(String line, LocalDate date) {
+        String[] fields = line.split(",", -1);
+        return fields[0].equals("D") ? parse(fields, date, 0) : null;
+    }
+
+    private static SettlementLine parse(String[] fields, LocalDate date, int number) {
+        if (fields.length != 3 || !fields[0].equals("D")) {
+            throw invalid(number, "data line");
+        }
+        try {
+            BigDecimal amount = parseAmount(fields[2], number);
+            if (amount.signum() <= 0) {
+                throw invalid(number, "amount");
+            }
+            return new SettlementLine(date, UUID.fromString(fields[1]), amount);
+        } catch (IllegalArgumentException e) {
+            throw invalid(number, "request id");
+        }
+    }
+
+    // 원 단위만 받는다. 700.0 은 700 이고 700.5 는 거절한다. 자릿수는 금액 열(NUMERIC(19, 0))에 맞춘다
+    private static BigDecimal parseAmount(String value, int number) {
+        try {
+            BigDecimal amount = new BigDecimal(value);
+            if (amount.stripTrailingZeros().scale() > 0) {
+                throw invalid(number, "amount scale");
+            }
+            if (amount.precision() - amount.scale() > 19) {
+                throw invalid(number, "amount digits");
+            }
+            return amount;
+        } catch (NumberFormatException e) {
+            throw invalid(number, "amount");
+        }
+    }
+
+    // 파일에 실린 완료 송금의 건수·합계(꼬리)
+    record Summary(long count, BigDecimal total) {}
+
+    private static InvalidSettlementFileException invalid(int line, String reason) {
+        return new InvalidSettlementFileException("settlement file invalid line=" + line + " reason=" + reason);
+    }
+
+    static final class InvalidSettlementFileException extends IllegalStateException {
+        InvalidSettlementFileException(String message) {
+            super(message);
+        }
+    }
+}
```

### `transfer/SettlementLine.java` (새로)

**왜:** 정산 줄 한 건.

```diff
diff --git a/interbank-service/src/main/java/com/pocketbank/transfer/SettlementLine.java b/interbank-service/src/main/java/com/pocketbank/transfer/SettlementLine.java
new file mode 100644
index 0000000..44ab088
--- /dev/null
+++ b/interbank-service/src/main/java/com/pocketbank/transfer/SettlementLine.java
@@ -0,0 +1,7 @@
+package com.pocketbank.transfer;
+
+import java.math.BigDecimal;
+import java.time.LocalDate;
+import java.util.UUID;
+
+record SettlementLine(LocalDate settlementDate, UUID requestId, BigDecimal amount) {}
```

### `transfer/SettlementReconciliationProperties.java` (새로)

**왜:** 내려받은 파일 폴더, 거슬러 볼 날 수.

```diff
diff --git a/interbank-service/src/main/java/com/pocketbank/transfer/SettlementReconciliationProperties.java b/interbank-service/src/main/java/com/pocketbank/transfer/SettlementReconciliationProperties.java
new file mode 100644
index 0000000..14d0e12
--- /dev/null
+++ b/interbank-service/src/main/java/com/pocketbank/transfer/SettlementReconciliationProperties.java
@@ -0,0 +1,14 @@
+package com.pocketbank.transfer;
+
+import jakarta.validation.constraints.Min;
+import jakarta.validation.constraints.NotNull;
+import java.nio.file.Path;
+import org.springframework.boot.context.properties.ConfigurationProperties;
+import org.springframework.validation.annotation.Validated;
+
+// workDir: 내려받은 정산 파일을 두는 곳
+// lookbackDays: 어제부터 이만큼 거슬러 끝나지 않은 정산일을 다시 돌린다. 상대 은행이나 이 서비스가 하루 넘게 멈춰도 놓치지 않는다
+@Validated
+@ConfigurationProperties(prefix = "pocketbank.settlement-reconciliation")
+record SettlementReconciliationProperties(
+        @NotNull Path workDir, @Min(1) int lookbackDays) {}
```

### `transfer/SettlementFileTasklet.java` (새로)

**왜:** 1단계: 받기 → 검사. 꼬리 건수·합계를 작업 실행 컨텍스트에 남겨 비교 단계에 넘긴다.

```diff
diff --git a/interbank-service/src/main/java/com/pocketbank/transfer/SettlementFileTasklet.java b/interbank-service/src/main/java/com/pocketbank/transfer/SettlementFileTasklet.java
new file mode 100644
index 0000000..4614afb
--- /dev/null
+++ b/interbank-service/src/main/java/com/pocketbank/transfer/SettlementFileTasklet.java
@@ -0,0 +1,42 @@
+package com.pocketbank.transfer;
+
+import com.pocketbank.external.ExternalBankApi;
+import java.io.IOException;
+import java.nio.file.Files;
+import java.nio.file.Path;
+import java.time.LocalDate;
+import org.springframework.batch.core.scope.context.ChunkContext;
+import org.springframework.batch.core.step.StepContribution;
+import org.springframework.batch.core.step.tasklet.Tasklet;
+import org.springframework.batch.infrastructure.item.ExecutionContext;
+import org.springframework.batch.infrastructure.repeat.RepeatStatus;
+import org.springframework.stereotype.Component;
+
+// 정산 파일을 받아 규격대로인지 검사한다. 틀리면 단계가 실패해 줄을 싣지 않는다. 꼬리 건수·합계는 비교 단계가 쓴다
+@Component
+class SettlementFileTasklet implements Tasklet {
+
+    static final String FILE_COUNT = "fileCount";
+    static final String FILE_TOTAL = "fileTotal";
+
+    private final ExternalBankApi externalBankApi;
+    private final SettlementReconciliationProperties properties;
+
+    SettlementFileTasklet(ExternalBankApi externalBankApi, SettlementReconciliationProperties properties) {
+        this.externalBankApi = externalBankApi;
+        this.properties = properties;
+    }
+
+    @Override
+    public RepeatStatus execute(StepContribution contribution, ChunkContext chunkContext) throws IOException {
+        LocalDate date = SettlementReconciliationJobConfig.settlementDate(chunkContext);
+        Files.createDirectories(properties.workDir());
+        Path file = SettlementFile.path(properties.workDir(), date);
+        externalBankApi.downloadSettlementFile(date, file);
+        SettlementFile.Summary summary = SettlementFile.verify(file, date);
+        ExecutionContext jobContext = SettlementReconciliationJobConfig.jobContext(chunkContext);
+        jobContext.putLong(FILE_COUNT, summary.count());
+        jobContext.putString(FILE_TOTAL, summary.total().toPlainString());
+        return RepeatStatus.FINISHED;
+    }
+}
```

### `transfer/SettlementReconciliationJobConfig.java` (새로)

**왜:** 작업 구성. 받기 단계는 DB 트랜잭션 없이(Resourceless) 돌고, 다시 돌 때마다 파일을 다시 받는다(`allowStartIfComplete`). 싣기 단계는 500줄 청크마다 커밋하고 읽은 위치를 실행 기록에 남긴다.

```diff
diff --git a/interbank-service/src/main/java/com/pocketbank/transfer/SettlementReconciliationJobConfig.java b/interbank-service/src/main/java/com/pocketbank/transfer/SettlementReconciliationJobConfig.java
new file mode 100644
index 0000000..8a57cb2
--- /dev/null
+++ b/interbank-service/src/main/java/com/pocketbank/transfer/SettlementReconciliationJobConfig.java
@@ -0,0 +1,130 @@
+package com.pocketbank.transfer;
+
+import java.nio.charset.StandardCharsets;
+import java.time.LocalDate;
+import javax.sql.DataSource;
+import org.springframework.batch.core.configuration.annotation.StepScope;
+import org.springframework.batch.core.job.Job;
+import org.springframework.batch.core.job.builder.JobBuilder;
+import org.springframework.batch.core.repository.JobRepository;
+import org.springframework.batch.core.scope.context.ChunkContext;
+import org.springframework.batch.core.step.Step;
+import org.springframework.batch.core.step.builder.StepBuilder;
+import org.springframework.batch.infrastructure.item.ExecutionContext;
+import org.springframework.batch.infrastructure.item.ItemProcessor;
+import org.springframework.batch.infrastructure.item.database.JdbcBatchItemWriter;
+import org.springframework.batch.infrastructure.item.database.builder.JdbcBatchItemWriterBuilder;
+import org.springframework.batch.infrastructure.item.file.FlatFileItemReader;
+import org.springframework.batch.infrastructure.item.file.builder.FlatFileItemReaderBuilder;
+import org.springframework.batch.infrastructure.support.transaction.ResourcelessTransactionManager;
+import org.springframework.beans.factory.annotation.Value;
+import org.springframework.boot.context.properties.EnableConfigurationProperties;
+import org.springframework.context.annotation.Bean;
+import org.springframework.context.annotation.Configuration;
+import org.springframework.core.io.FileSystemResource;
+import org.springframework.transaction.PlatformTransactionManager;
+
+// 정산 파일 대사 작업: 파일 받기·검사 → 줄 싣기(청크) → 우리 송금 건과 비교. 작업 인스턴스는 정산일마다 하나다
+@Configuration(proxyBeanMethods = false)
+@EnableConfigurationProperties(SettlementReconciliationProperties.class)
+class SettlementReconciliationJobConfig {
+
+    static final String JOB_NAME = "settlementReconciliation";
+    static final String DATE_PARAMETER = "settlementDate";
+    private static final int CHUNK_SIZE = 500;
+
+    static LocalDate settlementDate(ChunkContext chunkContext) {
+        return (LocalDate) chunkContext.getStepContext().getJobParameters().get(DATE_PARAMETER);
+    }
+
+    // 단계끼리, 그리고 작업을 시작한 쪽에 값을 넘기는 실행 단위 저장소. 실행 기록에 함께 저장된다
+    static ExecutionContext jobContext(ChunkContext chunkContext) {
+        return chunkContext
+                .getStepContext()
+                .getStepExecution()
+                .getJobExecution()
+                .getExecutionContext();
+    }
+
+    @Bean
+    Job settlementReconciliationJob(
+            JobRepository jobRepository, Step fetchSettlementFile, Step loadSettlementLines, Step compareSettlement) {
+        return new JobBuilder(JOB_NAME, jobRepository)
+                .start(fetchSettlementFile)
+                .next(loadSettlementLines)
+                .next(compareSettlement)
+                .build();
+    }
+
+    // 함정: 상대 은행 호출을 DB 트랜잭션 안에서 하지 않는다(Resourceless). 응답을 기다리는 동안 커넥션을 쥔다
+    // 함정: 다시 돌 때 이 단계도 다시 한다. 받은 파일은 재시작·다른 인스턴스에서는 없다
+    @Bean
+    Step fetchSettlementFile(JobRepository jobRepository, SettlementFileTasklet tasklet) {
+        return new StepBuilder("fetchSettlementFile", jobRepository)
+                .tasklet(tasklet, new ResourcelessTransactionManager())
+                .allowStartIfComplete(true)
+                .build();
+    }
+
+    // 청크마다 커밋하고 읽은 줄 수를 실행 기록에 남긴다. 중간에 실패하면 다음 실행이 그 줄부터 잇는다
+    // 함정: 다시 받은 파일이 처음과 다르면 앞 파일 줄과 섞인다. 비교 단계가 실린 줄을 꼬리와 대조해 막는다
+    @Bean
+    Step loadSettlementLines(
+            JobRepository jobRepository,
+            PlatformTransactionManager transactionManager,
+            FlatFileItemReader<String> settlementFileReader,
+            ItemProcessor<String, SettlementLine> settlementLineProcessor,
+            JdbcBatchItemWriter<SettlementLine> settlementLineWriter) {
+        return new StepBuilder("loadSettlementLines", jobRepository)
+                .<String, SettlementLine>chunk(CHUNK_SIZE)
+                .transactionManager(transactionManager)
+                .reader(settlementFileReader)
+                .processor(settlementLineProcessor)
+                .writer(settlementLineWriter)
+                .build();
+    }
+
+    @Bean
+    Step compareSettlement(
+            JobRepository jobRepository,
+            PlatformTransactionManager transactionManager,
+            SettlementCompareTasklet tasklet) {
+        return new StepBuilder("compareSettlement", jobRepository)
+                .tasklet(tasklet, transactionManager)
+                .build();
+    }
+
+    @Bean
+    @StepScope
+    FlatFileItemReader<String> settlementFileReader(
+            @Value("#{jobParameters['" + DATE_PARAMETER + "']}") LocalDate date,
+            SettlementReconciliationProperties properties) {
+        return new FlatFileItemReaderBuilder<String>()
+                .name("settlementFileReader")
+                .resource(new FileSystemResource(SettlementFile.path(properties.workDir(), date)))
+                .encoding(StandardCharsets.UTF_8.name())
+                .lineMapper((line, number) -> line)
+                .build();
+    }
+
+    // 머리·꼬리 줄은 걸러 낸다(null)
+    @Bean
+    @StepScope
+    ItemProcessor<String, SettlementLine> settlementLineProcessor(
+            @Value("#{jobParameters['" + DATE_PARAMETER + "']}") LocalDate date) {
+        return line -> SettlementFile.dataLine(line, date);
+    }
+
+    @Bean
+    JdbcBatchItemWriter<SettlementLine> settlementLineWriter(DataSource dataSource) {
+        return new JdbcBatchItemWriterBuilder<SettlementLine>()
+                .dataSource(dataSource)
+                .sql("INSERT INTO settlement_lines (settlement_date, request_id, amount) VALUES (?, ?, ?)")
+                .itemPreparedStatementSetter((line, statement) -> {
+                    statement.setObject(1, line.settlementDate());
+                    statement.setObject(2, line.requestId());
+                    statement.setBigDecimal(3, line.amount());
+                })
+                .build();
+    }
+}
```

### `transfer/SettlementCompareTasklet.java` (새로)

**왜:** 양쪽 비교. 먼저 실린 줄의 건수·합계를 파일 꼬리와 대조한다. 다시 받은 파일이 처음과 달라 줄이 섞였으면 여기서 실패한다. 그다음 그날 우리 송금 건(요청 시각의 한국 날짜)과 그날 정산 줄을 FULL OUTER JOIN 해 다른 것만 넣는다. 넣기와 단계 완료 기록이 한 트랜잭션이라 끝난 비교가 다시 돌지 않는다. 알림은 보내지 않고 건수만 남긴다(커밋 전에 알리면 롤백돼도 알림이 간다).

```diff
diff --git a/interbank-service/src/main/java/com/pocketbank/transfer/SettlementCompareTasklet.java b/interbank-service/src/main/java/com/pocketbank/transfer/SettlementCompareTasklet.java
new file mode 100644
index 0000000..a7c19f4
--- /dev/null
+++ b/interbank-service/src/main/java/com/pocketbank/transfer/SettlementCompareTasklet.java
@@ -0,0 +1,107 @@
+package com.pocketbank.transfer;
+
+import java.math.BigDecimal;
+import java.time.Clock;
+import java.time.LocalDate;
+import java.time.OffsetDateTime;
+import java.time.ZoneOffset;
+import java.time.temporal.ChronoUnit;
+import java.util.List;
+import java.util.UUID;
+import org.slf4j.Logger;
+import org.slf4j.LoggerFactory;
+import org.springframework.batch.core.scope.context.ChunkContext;
+import org.springframework.batch.core.step.StepContribution;
+import org.springframework.batch.core.step.tasklet.Tasklet;
+import org.springframework.batch.infrastructure.item.ExecutionContext;
+import org.springframework.batch.infrastructure.repeat.RepeatStatus;
+import org.springframework.jdbc.core.simple.JdbcClient;
+import org.springframework.stereotype.Component;
+
+// 그날 정산 줄과 그날 우리 송금 건을 맞대어 다른 것을 settlement_mismatches 에 쌓는다. 알림은 작업이 끝난 뒤 보낸다
+// 대사 표는 엔티티가 없고 양쪽 전체 비교(FULL OUTER JOIN)라 순수 SQL(JdbcClient)로 쓴다
+@Component
+class SettlementCompareTasklet implements Tasklet {
+
+    static final String MISMATCH_COUNT = "mismatchCount";
+    private static final Logger log = LoggerFactory.getLogger(SettlementCompareTasklet.class);
+    // 전체는 settlement_mismatches 에 있다. 상대 파일이 비면 그날 송금 전부가 한 줄에 실린다
+    private static final int LOGGED_IDS = 100;
+
+    private static final String INSERT_MISMATCHES = """
+            WITH ours AS (
+                SELECT public_id, status, amount
+                FROM interbank_transfers
+                WHERE requested_at >= :dayStart AND requested_at < :dayEnd
+            ), lines AS (
+                SELECT request_id, amount FROM settlement_lines WHERE settlement_date = :date
+            )
+            INSERT INTO settlement_mismatches
+                (settlement_date, request_id, kind, our_status, our_amount, bank_amount, detected_at)
+            SELECT :date,
+                   COALESCE(o.public_id, l.request_id),
+                   CASE WHEN l.request_id IS NULL THEN 'MISSING_IN_BANK'
+                        WHEN o.public_id IS NULL THEN 'NOT_IN_OURS'
+                        WHEN o.status <> 'SUCCEEDED' THEN 'NOT_SUCCEEDED_IN_OURS'
+                        ELSE 'AMOUNT_DIFFERS' END,
+                   o.status, o.amount, l.amount, :now
+            FROM ours o FULL OUTER JOIN lines l ON l.request_id = o.public_id
+            WHERE (l.request_id IS NULL AND o.status = 'SUCCEEDED')
+               OR o.public_id IS NULL
+               OR (l.request_id IS NOT NULL AND o.status <> 'SUCCEEDED')
+               OR o.amount <> l.amount
+            """;
+
+    private final JdbcClient jdbcClient;
+    private final Clock clock;
+
+    SettlementCompareTasklet(JdbcClient jdbcClient, Clock clock) {
+        this.jdbcClient = jdbcClient;
+        this.clock = clock;
+    }
+
+    @Override
+    public RepeatStatus execute(StepContribution contribution, ChunkContext chunkContext) {
+        LocalDate date = SettlementReconciliationJobConfig.settlementDate(chunkContext);
+        ExecutionContext jobContext = SettlementReconciliationJobConfig.jobContext(chunkContext);
+        SettlementFile.Summary file = new SettlementFile.Summary(
+                jobContext.getLong(SettlementFileTasklet.FILE_COUNT),
+                new BigDecimal(jobContext.getString(SettlementFileTasklet.FILE_TOTAL)));
+        SettlementFile.Summary loaded = jdbcClient
+                .sql("SELECT count(*), COALESCE(sum(amount), 0) FROM settlement_lines WHERE settlement_date = ?")
+                .param(date)
+                .query((rs, n) -> new SettlementFile.Summary(rs.getLong(1), rs.getBigDecimal(2)))
+                .single();
+        if (loaded.count() != file.count() || loaded.total().compareTo(file.total()) != 0) {
+            throw new IllegalStateException("settlement lines differ from the file date=" + date);
+        }
+        jdbcClient
+                .sql(INSERT_MISMATCHES)
+                .param("date", date)
+                .param("dayStart", dayStart(date))
+                .param("dayEnd", dayStart(date.plusDays(1)))
+                .param("now", OffsetDateTime.now(clock).truncatedTo(ChronoUnit.MICROS))
+                .update();
+        List<UUID> mismatched = jdbcClient
+                .sql("SELECT request_id FROM settlement_mismatches WHERE settlement_date = ? ORDER BY request_id")
+                .param(date)
+                .query(UUID.class)
+                .list();
+        if (!mismatched.isEmpty()) {
+            log.warn(
+                    "settlement mismatch date={} count={} requestIds(first {})={}",
+                    date,
+                    mismatched.size(),
+                    LOGGED_IDS,
+                    mismatched.subList(0, Math.min(LOGGED_IDS, mismatched.size())));
+        }
+        jobContext.putInt(MISMATCH_COUNT, mismatched.size());
+        return RepeatStatus.FINISHED;
+    }
+
+    private static OffsetDateTime dayStart(LocalDate date) {
+        return date.atStartOfDay(SettlementReconciliation.SETTLEMENT_ZONE)
+                .toOffsetDateTime()
+                .withOffsetSameInstant(ZoneOffset.UTC);
+    }
+}
```

### `transfer/SettlementReconciliation.java` (새로)

**왜:** 예약 실행. 매시 30분(01:30~23:30)에 최근 7일 중 끝나지 않은 정산일을 오래된 날부터 돌린다. 끝난 정산일은 Batch가 거절하고(`JobInstanceAlreadyCompleteException`), 실패한 정산일은 같은 파라미터로 다시 시작하면 이어서 돈다. 완료된 뒤에만 불일치를 알린다. 실행 중으로 남은 기록(도중에 죽은 실행)은 알려서 사람이 정리한다.

```diff
diff --git a/interbank-service/src/main/java/com/pocketbank/transfer/SettlementReconciliation.java b/interbank-service/src/main/java/com/pocketbank/transfer/SettlementReconciliation.java
new file mode 100644
index 0000000..a0acfa6
--- /dev/null
+++ b/interbank-service/src/main/java/com/pocketbank/transfer/SettlementReconciliation.java
@@ -0,0 +1,94 @@
+package com.pocketbank.transfer;
+
+import java.time.Clock;
+import java.time.LocalDate;
+import java.time.ZoneId;
+import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
+import org.slf4j.Logger;
+import org.slf4j.LoggerFactory;
+import org.springframework.batch.core.BatchStatus;
+import org.springframework.batch.core.job.Job;
+import org.springframework.batch.core.job.JobExecution;
+import org.springframework.batch.core.job.parameters.InvalidJobParametersException;
+import org.springframework.batch.core.job.parameters.JobParameters;
+import org.springframework.batch.core.job.parameters.JobParametersBuilder;
+import org.springframework.batch.core.launch.JobExecutionAlreadyRunningException;
+import org.springframework.batch.core.launch.JobInstanceAlreadyCompleteException;
+import org.springframework.batch.core.launch.JobOperator;
+import org.springframework.batch.core.launch.JobRestartException;
+import org.springframework.scheduling.annotation.Scheduled;
+import org.springframework.stereotype.Component;
+
+// 끝나지 않은 최근 정산일의 정산 파일 대사를 오래된 날부터 돌린다. 끝난 정산일은 Spring Batch 가 다시 돌리지 않는다
+// 실패한 정산일은 같은 정산일로 다시 시작하면 실패한 단계부터 잇는다
+@Component
+class SettlementReconciliation {
+
+    static final String SETTLEMENT_ZONE_ID = "Asia/Seoul";
+    // 함정: 상대 은행은 요청 시각을 한국 날짜로 잘라 정산일을 정한다. 우리 송금 건도 같은 기준으로 모은다
+    static final ZoneId SETTLEMENT_ZONE = ZoneId.of(SETTLEMENT_ZONE_ID);
+
+    private static final Logger log = LoggerFactory.getLogger(SettlementReconciliation.class);
+
+    private final JobOperator jobOperator;
+    private final Job settlementReconciliationJob;
+    private final InterbankAlerts alerts;
+    private final Clock clock;
+    private final int lookbackDays;
+
+    SettlementReconciliation(
+            JobOperator jobOperator,
+            Job settlementReconciliationJob,
+            InterbankAlerts alerts,
+            Clock clock,
+            SettlementReconciliationProperties properties) {
+        this.jobOperator = jobOperator;
+        this.settlementReconciliationJob = settlementReconciliationJob;
+        this.alerts = alerts;
+        this.clock = clock;
+        this.lookbackDays = properties.lookbackDays();
+    }
+
+    @Scheduled(cron = "${pocketbank.settlement-reconciliation.cron}", zone = SETTLEMENT_ZONE_ID)
+    @SchedulerLock(name = "settlement-reconciliation", lockAtMostFor = "PT30M")
+    void run() {
+        LocalDate today = LocalDate.now(clock.withZone(SETTLEMENT_ZONE));
+        for (int daysAgo = lookbackDays; daysAgo >= 1; daysAgo--) {
+            reconcile(today.minusDays(daysAgo));
+        }
+    }
+
+    BatchStatus reconcile(LocalDate date) {
+        JobParameters parameters = new JobParametersBuilder()
+                .addLocalDate(SettlementReconciliationJobConfig.DATE_PARAMETER, date)
+                .toJobParameters();
+        try {
+            JobExecution execution = jobOperator.start(settlementReconciliationJob, parameters);
+            if (execution.getStatus() != BatchStatus.COMPLETED) {
+                log.error("settlement reconciliation failed date={} status={}", date, execution.getStatus());
+                alerts.reportSettlementFailed();
+                return execution.getStatus();
+            }
+            int mismatches = execution.getExecutionContext().getInt(SettlementCompareTasklet.MISMATCH_COUNT);
+            if (mismatches > 0) {
+                log.error("settlement mismatch date={} count={}", date, mismatches);
+                alerts.reportSettlementMismatch(mismatches);
+            } else {
+                log.info("settlement reconciliation ok date={}", date);
+            }
+            return BatchStatus.COMPLETED;
+        } catch (JobInstanceAlreadyCompleteException e) {
+            log.debug("settlement already reconciled date={}", date);
+            return BatchStatus.COMPLETED;
+        } catch (JobExecutionAlreadyRunningException e) {
+            // 함정: 예약 작업 잠금으로 한 인스턴스만 돌아, 실행 중으로 남은 기록은 대개 도중에 죽은 실행이다. 그대로 두면 그날은 영영 막힌다
+            log.error("settlement reconciliation still marked running date={}", date);
+            alerts.reportSettlementFailed();
+            return BatchStatus.STARTED;
+        } catch (JobRestartException | InvalidJobParametersException e) {
+            log.error("settlement reconciliation not started date={}", date, e);
+            alerts.reportSettlementFailed();
+            return BatchStatus.FAILED;
+        }
+    }
+}
```

### `interbank-service/src/main/resources/application.yml`

**왜:** 앱이 뜰 때 Batch가 작업을 자동 실행하지 않게 끈다. 실행 주기, 거슬러 볼 날 수, 파일 폴더.

```diff
diff --git a/hyunsu/interbank-service/src/main/resources/application.yml b/hyunsu/interbank-service/src/main/resources/application.yml
index e2f3232..0e5ca1c 100644
--- a/hyunsu/interbank-service/src/main/resources/application.yml
+++ b/hyunsu/interbank-service/src/main/resources/application.yml
@@ -41,6 +41,11 @@ spring:
       pool:
         size: 2
 
+  # 대사 작업은 예약 작업(SettlementReconciliation)이 정산일을 넣어 돌린다. 앱이 뜰 때 돌리지 않는다
+  batch:
+    job:
+      enabled: false
+
   config:
     import: optional:file:.env[.properties]
 
@@ -84,3 +89,9 @@ pocketbank:
     cron: "0 30 3 * * *"
     # 이보다 오래 묶인 보류만 본다. 송금은 수동 확인 전까지 30분 안에 닫힌다
     min-age: 1h
+  settlement-reconciliation:
+    # 정산 파일 대사(한국 시간). 매시 돌지만 끝난 정산일은 다시 돌지 않고, 실패한 정산일은 다음 시각에 다시 받는다. "-" 면 끈다
+    # 01:30 부터 돈다. 자정 직전 송금이 복구 작업으로 닫히기 전에 비교하면 우리 쪽 미확정을 불일치로 알린다
+    cron: "0 30 1-23 * * *"
+    lookback-days: 7
+    work-dir: ${POCKETBANK_SETTLEMENT_WORK_DIR:${java.io.tmpdir}/pocketbank-settlements}
```

## 테스트

| 테스트 | 확인하는 것 |
|---|---|
| `SettlementReconciliationTest` 파일과_다른_송금만_종류별로_기록하고_건수를_한_번_알린다 (새로) | 네 종류 불일치(FAILED·UNKNOWN 각각), 정상 건 제외, 한국 날짜 경계(0시 포함, 다음 날 0시·전날 23:59:59 제외), 알림 1번에 건수 5 |
| 〃 모두_맞으면_알리지_않는다 (새로) | `700.0`과 `700`은 같다. 파일에 없는 FAILED는 불일치가 아니다 |
| 〃 끝난_정산일은_다시_돌리지_않는다 (새로) | 두 번째 실행은 파일을 받지 않고 알림도 없다 |
| 〃 파일이_아직_없으면_실패로_알리고_다음_회차에_이어서_끝낸다 (새로) | 404 → FAILED·알림, 같은 정산일 다시 시작 → 완료 |
| 〃 줄을_싣다_실패하면_다음_회차가_파일을_다시_받아_실린_줄_다음부터_이어서_끝낸다 (새로) | 601줄 파일. 다른 트랜잭션이 550번째 줄을 쥐어 두 번째 청크가 락 대기 상한으로 실패 → 첫 청크 499줄만 남음 → 로컬 파일을 지워도 다시 받아 그다음 줄부터 이어 601줄 완료 |
| 〃 이어_싣는_사이_상대가_금액이_다른_파일을_다시_내면_비교하지_않고_실패로_알린다 (새로) | 건수는 같고 합계가 다르면 비교하지 않는다 |
| 〃 실린_줄이_파일과_다르면_비교하지_않고_실패로_알린다 (새로) | 앞서 실린 다른 줄이 남아 있으면 비교하지 않는다 |
| 〃 꼬리가_맞지_않거나_줄이_깨진_파일은_싣지_않고_실패로_알린다 (새로) | 꼬리 없음, 건수·합계 다름, 19자리 초과, 소수 금액, 요청 번호 형식, 중복, 꼬리 뒤 줄, 다른 날짜 머리 → 한 줄도 싣지 않음 |
| 〃 청크보다_긴_파일도_끝줄이_틀리면_앞줄까지_하나도_싣지_않는다 (새로) | 601줄 파일의 끝줄이 중복이거나 너무 길어도 앞 청크를 싣지 않는다(검사가 먼저) |
| `SettlementReconciliationRunTest` (새로) | 한국 날짜로 어제부터 거슬러 오래된 날부터 돌린다. 실행 중으로 남은 정산일은 알린다 |
| `ExternalBankApiTest` 정산_파일을_그대로_내려받고_아직_없으면_예외 (새로) | 200은 파일로 저장, 404는 예외 |
| `InterbankAlertsTest` 알림 2개 (새로) | 수준·fingerprint |
| `AppDbRolePrivilegeTest` (추가) | 앱 계정이 대사 기록·정산 줄을 고치거나 지우지 못하고, 작업 실행 기록을 지우지 못한다 |

## 검증

- 재현: 첫 테스트가 작업이 없어서 실패(컴파일) → 작업을 만든 뒤 통과
- 돌연변이 30개 모두 잡힘:
  - 비교 SQL: 종류 넷 각각 제거, 파일 없는 건의 상태 무시, 날짜 경계(포함·제외 뒤집기), 정산 줄 날짜 조건 제거
  - 기준: 정산일 기준을 UTC로
  - 파일 검사: 머리, 꼬리 뒤 줄, 건수, 합계, 중복, 소수, 자릿수, 꼬리 없음
  - 실행: 받기 단계 재실행 끄기, 실패 알림 제거, 불일치 알림 제거, 실행 중 알림 제거, 날짜를 UTC로, 최근 날부터, 오늘 포함
  - 재시작: 싣기를 매번 처음부터(`saveState(false)`), 실린 줄 ↔ 꼬리 대조 제거, 건수만 대조
- 돌연변이로 찾아 고친 것:
  - 중복·자릿수 검사를 지워도 DB 제약이 실패시켜, 테스트가 이를 구분하지 못했다. 앞 청크가 이미 실리는 진짜 문제를 보도록 601줄 테스트를 더했다
  - 자릿수 검사(`setScale(0)`)가 소수 금액에서 예외를 던져 소수 검사를 대신하고 있었다 → 정수부 자릿수로 바꿨다
  - 꼬리 건수를 중복을 뺀 요청 번호 수와 비교해 중복까지 대신 잡고 있었다 → 줄 수와 비교
  - 건수만 같고 합계가 다른 경우를 테스트가 못 봤다 → 이어 싣는 사이 금액이 바뀐 파일 테스트를 더했다
- 비교 SQL의 `ON CONFLICT DO NOTHING`은 뺐다. 넣기와 단계 완료 기록이 한 트랜잭션이라 끝난 비교는 다시 돌지 않는다(가상 방어)
- `./gradlew check`: 종료 코드 0. interbank-service 테스트 89개

## 검토 결과

반례만 찾는 비판 에이전트 2개.

- **MUST FIX (고침)**
  - 대사 도중 프로세스가 죽으면 실행이 STARTED로 남아 그 정산일은 `JobExecutionAlreadyRunningException`만 나고 알림 없이 영영 막혔다. ShedLock으로 한 인스턴스만 돌아 이 예외는 대개 죽은 실행이다 → 실패 알림을 보내 사람이 정리한다(자동 정리는 DEFER)
  - 늘 "어제"만 돌려 상대 은행이나 이 서비스가 하루 넘게 멈추면 그날은 다시 시도하지 않았다 → 최근 7일 중 끝나지 않은 정산일을 오래된 날부터 돈다
- **SHOULD IMPROVE (고침)**
  - 다시 받은 파일이 처음과 다르면 이어 싣는 줄이 앞 파일 줄과 섞였다 → 비교 전에 실린 줄 건수·합계를 꼬리와 대조
  - 불일치 알림이 비교 단계 트랜잭션 안(커밋 전)에서 나갔다 → 완료된 뒤 실행기에서 알림. 로그의 요청 번호는 앞 100개까지(전체는 표)
  - 00:30 비교는 자정 직전 송금이 아직 UNKNOWN이라 오탐을 냈다 → 01:30부터
  - 테스트 공백: 청크를 커밋한 뒤 실패하고 잇는 경로, 청크를 넘는 정상 파일, 실행 날짜 계산(UTC로 바꿔도 통과) → 테스트 추가
  - 중복 주석(파일을 다시 받는 이유 두 곳), `@Scheduled` 시간대 문자열과 상수 따로 → 정리. 송금 모듈 설명의 "트랜잭션을 열지 않는다"가 대사 작업과 맞지 않음 → 범위를 좁힘
- **DEFER**
  - `interbank_transfers.requested_at` 인덱스는 미완료 상태만 담는 부분 인덱스다. 그날 전체를 찾으려면 표를 다 읽고, 이력이 쌓이면 `statement_timeout=5s`를 넘을 수 있다. 실험 안 함. 레슨 26(인덱스와 실행 계획)에서 측정하고 정한다
  - 대사는 그 시점의 우리 상태로 한 번만 기록한다. 01:30에도 MANUAL_REVIEW인 건은 불일치로 남고, 나중에 닫혀도 다시 보지 않는다(사람이 확인할 건이라 맞는 결과지만 해소 표시는 없다)
  - 실행 중으로 남은 기록의 자동 정리(`JobOperator.recover` 등). 살아 있는 실행과 구분할 방법이 필요하다
  - 앱 계정이 `batch_job_execution`을 UPDATE할 수 있어 상태를 위조할 수 있다. Batch가 쓰려면 필요하다. `batch_job_instance`·`batch_job_execution_params` UPDATE가 꼭 필요한지는 확인 안 함
  - 자정 경계에서 서버 간 시계가 다르면 NOT_IN_OURS·MISSING_IN_BANK가 쌍으로 생길 수 있다. 정산일은 우리가 보낸 `requestedAt` 하나로 양쪽이 자르므로 같은 값이면 어긋나지 않는다
- **ALTERNATIVE**
  - Batch 없이: 파일 검사 → `JdbcClient` 배치 INSERT를 트랜잭션 하나로 → 정산일 UNIQUE 실행 표. 하루 파일이 작으면 더 단순하고 섞여 싣는 문제도 없다. 청크 재시작·실행 이력이 필요 없어질 때 고를 수 있다
  - 머리 줄은 `linesToSkip(1)`, 줄 나누기는 `DelimitedLineTokenizer`로도 된다. 꼬리를 거르는 처리가 남아 지금 방식을 유지했다
  - 상대 파일이 비면(`T,0,0`) 그날 SUCCEEDED 전부가 MISSING_IN_BANK다. 0건 파일을 따로 경고하는 방법이 있다(3단계에서 가짜 은행 재시작과 함께 본다)
- **KEEP**
  - 금액이 NULL인 REQUESTED·FAILED 건의 분류, 날짜 경계, 받기 단계가 DB 트랜잭션 밖인 것, V3가 6.0.6 스키마와 같은 것은 반례를 찾지 못했다
  - 예외 메시지·`exit_message`·단계 컨텍스트에는 계좌번호가 없다(줄 번호, 요청 번호 UUID, 읽은 줄 수, 꼬리 건수·합계)
  - `SETTLEMENT_ZONE` 함정 주석은 가짜 은행에도 있지만 서로 다른 앱이라 둔다

## 리뷰 반영 2 (에이전트 3개 검증 → 사용자 선택)

위 "운영 코드·설정"은 리뷰 전 diff다. 이 절의 diff는 리뷰 전 → 지금이다.

### 사용자 결정

- 고칠 범위: 정합성 · 파일 동일성·정리 · 책임 분리 · 불필요 코드·권한 네 묶음 모두
- 싣기 구조: **청크 유지 + 해시**(한 트랜잭션 Tasklet 대신)
- 처음 검사를 통과한 파일의 SHA-256을 남기고 덮어쓰지 않는다. 재시작 때 같은 파일인지 확인한다
- 상대 은행의 요청 번호 정렬 규격을 써서 `HashSet` 대신 바로 앞 요청 번호와 비교한다
- 파일 크기 상한을 둔다. 정상 종료뿐 아니라 강제 종료로 남은 파일도 정리한다
- 적용한 마이그레이션(V3)은 고치지 않고 V5로 권한을 회수한다. 권한을 줄인 뒤 실패·재시작 테스트를 돌린다
- 새 추상화·클래스를 들이지 않는다

### 검증에서 나온 것과 처리

| 구분 | 내용 | 처리 |
|---|---|---|
| SHOULD IMPROVE | 비교 단계의 INSERT와 단계 완료 기록은 다른 트랜잭션이다(Batch 6.0.6 `TaskletStep`·`AbstractStep`). 그 사이에 멈추면 비교가 다시 돌아 `uq_settlement_mismatches`에 걸리고, 그 정산일은 영영 실패한다. 처음 문서의 "가상 방어라 ON CONFLICT를 뺀다"는 근거가 틀렸다 | `ON CONFLICT DO NOTHING` |
| SHOULD IMPROVE | 불일치 건수를 작업 실행 컨텍스트로 넘긴다. 비교 단계가 끝난 뒤 컨텍스트를 저장하기 전에 멈추면 `getInt`가 실패하고 알림이 나가지 않는다 | 건수를 `settlement_mismatches`에서 센다 |
| ALTERNATIVE → 반영 | `run()`이 작업 밖에서 난 예외(실행 기록 저장 실패 등)를 잡지 않아 나머지 정산일을 건너뛴다 | 정산일마다 `RuntimeException`을 잡고 실패를 알린다 |
| 반영 | 다시 받은 파일이 같은 파일인지 꼬리의 건수·합계로만 본다. 건수와 합계가 같은 다른 파일은 섞여 실린 채 COMPLETED가 된다 | 처음 파일의 SHA-256을 `settlement_files`에 남기고 다르면 멈춘다(`settlement-file-changed` ERROR) |
| 반영 | 받다가 끊긴 파일이 최종 경로에 남는다 | `.part`로 받고 검사·해시 확인 뒤 `ATOMIC_MOVE`. 작업이 끝나면 폴더를 비운다 |
| 반영 | `HashSet`이 파일의 모든 요청 번호를 메모리에 담는다 | 정렬 규격 + 앞 줄 비교 |
| 반영 | 응답 크기 상한이 없다 | `max-file-size: 50MB`, 받으면서 센다 |
| 반영 | 작업 구성과 실행 데이터 접근이 섞임(`settlementDate`·`jobContext` 정적 헬퍼), 컨텍스트 키가 세 클래스에 흩어짐 | Tasklet을 `@StepScope`로 두고 정산일을 생성자로 주입받는다. 컨텍스트로 넘기던 값은 표에서 읽는다 |
| 반영 | V3이 Batch가 고치지 않는 두 표(`batch_job_instance`, `batch_job_execution_params`)에 UPDATE 권한을 줌 | V5에서 REVOKE |
| 반영 | 안 쓰는 `spring-boot-starter-batch-jdbc-test`, 직접 만든 줄 그대로 매퍼, 같은 말을 반복하는 처리기 주석 | 삭제, `PassThroughLineMapper` |
| 반영 | `SETTLEMENT_ZONE`이 실행기에 있음 | 파일 규격(`SettlementFile`)으로 옮김 |

### 사용자가 확인하라고 한 것

- **문자열 변환(`toPlainString` ↔ `new BigDecimal`)**: 꼬리 합계를 실행 컨텍스트로 넘길 때만 쓰였다. 합계는 이제 `settlement_files`에 있고, 비교 단계는 꼬리를 다시 대조하지 않는다. 그래서 변환 자체가 없어졌다. Batch 기본 직렬화기가 `BigDecimal`을 그대로 저장한다는 에이전트의 확인은 그냥 두었다(더 쓰는 곳 없음)
- **`InvalidSettlementFileException`**: 이 타입으로 잡거나 분류하는 곳이 운영·테스트 어디에도 없다. 알림은 `BatchStatus`로만 나뉘고, 실패 원인은 단계 실행 기록의 exit 메시지에 남는다(`settlement file invalid line=… reason=…`). 그래서 지우고 `IllegalStateException`으로 바꿨다. 분류가 필요한 "파일이 바뀜"은 예외 타입이 아니라 전용 알림으로 나눴다
- **`.encoding(UTF_8)`은 지우지 않았다**: 기본값과 같지만, 파일 인코딩은 상대 은행 규격이다(국내 은행 파일은 EUC-KR인 경우가 있다). `verify`도 UTF-8을 직접 적어 읽는다. 두 곳이 같은 인코딩으로 읽어야 하니 적어 두는 쪽이 맞다고 판단했다

### 빠진 것·바꾼 판단

- **비교 단계의 "실린 줄 ↔ 꼬리 건수·합계" 재확인을 지웠다.** 섞여 실리는 경로를 받기 단계의 해시가 막는다. 그래서 이 대조가 막던 일이 앱 안에서는 더 생기지 않는다. 이 대조를 보던 테스트 "실린 줄이 파일과 다르면…"(DB에 손으로 줄을 넣는 상황)도 함께 지웠다
- **받기 단계 시작 때 폴더를 비우는 코드는 넣었다가 뺐다.** 작업이 끝날 때(성공·실패 모두) 폴더를 비우므로, 강제 종료로 남은 파일도 다음 작업이 끝날 때 지워진다. 같은 정산일의 `.part`는 새로 쓸 때 잘리고, 최종 파일은 이동이 덮어쓴다
- **`.part` + 원자적 이동**: 작업이 끝나면 폴더를 비우고 싣기는 받기가 성공한 뒤에만 읽는다. 그래서 테스트로는 "최종 경로에 바로 쓰기"와 구분되지 않는다. 그래도 "최종 이름 = 검사를 통과한 파일"이라는 불변식을 운영자가 믿을 수 있게 남겼다

### `java/com/pocketbank/transfer/SettlementCompareTasklet.java`

```diff
--- a/interbank-service/src/main/java/com/pocketbank/transfer/SettlementCompareTasklet.java
+++ b/interbank-service/src/main/java/com/pocketbank/transfer/SettlementCompareTasklet.java
@@ -1,33 +1,26 @@
 package com.pocketbank.transfer;
 
-import java.math.BigDecimal;
 import java.time.Clock;
 import java.time.LocalDate;
 import java.time.OffsetDateTime;
 import java.time.ZoneOffset;
 import java.time.temporal.ChronoUnit;
-import java.util.List;
-import java.util.UUID;
-import org.slf4j.Logger;
-import org.slf4j.LoggerFactory;
+import org.springframework.batch.core.configuration.annotation.StepScope;
 import org.springframework.batch.core.scope.context.ChunkContext;
 import org.springframework.batch.core.step.StepContribution;
 import org.springframework.batch.core.step.tasklet.Tasklet;
-import org.springframework.batch.infrastructure.item.ExecutionContext;
 import org.springframework.batch.infrastructure.repeat.RepeatStatus;
+import org.springframework.beans.factory.annotation.Value;
 import org.springframework.jdbc.core.simple.JdbcClient;
 import org.springframework.stereotype.Component;
 
 // 그날 정산 줄과 그날 우리 송금 건을 맞대어 다른 것을 settlement_mismatches 에 쌓는다. 알림은 작업이 끝난 뒤 보낸다
 // 대사 표는 엔티티가 없고 양쪽 전체 비교(FULL OUTER JOIN)라 순수 SQL(JdbcClient)로 쓴다
 @Component
+@StepScope
 class SettlementCompareTasklet implements Tasklet {
 
-    static final String MISMATCH_COUNT = "mismatchCount";
-    private static final Logger log = LoggerFactory.getLogger(SettlementCompareTasklet.class);
-    // 전체는 settlement_mismatches 에 있다. 상대 파일이 비면 그날 송금 전부가 한 줄에 실린다
-    private static final int LOGGED_IDS = 100;
-
+    // 함정: 다시 돌아도 같은 결과여야 한다(ON CONFLICT). 이 INSERT 와 단계 완료 기록은 다른 트랜잭션이라 그 사이에 멈추면 이 단계가 다시 돈다
     private static final String INSERT_MISMATCHES = """
             WITH ours AS (
                 SELECT public_id, status, amount
@@ -50,31 +43,24 @@
                OR o.public_id IS NULL
                OR (l.request_id IS NOT NULL AND o.status <> 'SUCCEEDED')
                OR o.amount <> l.amount
+            ON CONFLICT (settlement_date, request_id) DO NOTHING
             """;
 
     private final JdbcClient jdbcClient;
     private final Clock clock;
+    private final LocalDate date;
 
-    SettlementCompareTasklet(JdbcClient jdbcClient, Clock clock) {
+    SettlementCompareTasklet(
+            JdbcClient jdbcClient,
+            Clock clock,
+            @Value("#{jobParameters['" + SettlementReconciliationJobConfig.DATE_PARAMETER + "']}") LocalDate date) {
         this.jdbcClient = jdbcClient;
         this.clock = clock;
+        this.date = date;
     }
 
     @Override
     public RepeatStatus execute(StepContribution contribution, ChunkContext chunkContext) {
-        LocalDate date = SettlementReconciliationJobConfig.settlementDate(chunkContext);
-        ExecutionContext jobContext = SettlementReconciliationJobConfig.jobContext(chunkContext);
-        SettlementFile.Summary file = new SettlementFile.Summary(
-                jobContext.getLong(SettlementFileTasklet.FILE_COUNT),
-                new BigDecimal(jobContext.getString(SettlementFileTasklet.FILE_TOTAL)));
-        SettlementFile.Summary loaded = jdbcClient
-                .sql("SELECT count(*), COALESCE(sum(amount), 0) FROM settlement_lines WHERE settlement_date = ?")
-                .param(date)
-                .query((rs, n) -> new SettlementFile.Summary(rs.getLong(1), rs.getBigDecimal(2)))
-                .single();
-        if (loaded.count() != file.count() || loaded.total().compareTo(file.total()) != 0) {
-            throw new IllegalStateException("settlement lines differ from the file date=" + date);
-        }
         jdbcClient
                 .sql(INSERT_MISMATCHES)
                 .param("date", date)
@@ -82,25 +68,11 @@
                 .param("dayEnd", dayStart(date.plusDays(1)))
                 .param("now", OffsetDateTime.now(clock).truncatedTo(ChronoUnit.MICROS))
                 .update();
-        List<UUID> mismatched = jdbcClient
-                .sql("SELECT request_id FROM settlement_mismatches WHERE settlement_date = ? ORDER BY request_id")
-                .param(date)
-                .query(UUID.class)
-                .list();
-        if (!mismatched.isEmpty()) {
-            log.warn(
-                    "settlement mismatch date={} count={} requestIds(first {})={}",
-                    date,
-                    mismatched.size(),
-                    LOGGED_IDS,
-                    mismatched.subList(0, Math.min(LOGGED_IDS, mismatched.size())));
-        }
-        jobContext.putInt(MISMATCH_COUNT, mismatched.size());
         return RepeatStatus.FINISHED;
     }
 
     private static OffsetDateTime dayStart(LocalDate date) {
-        return date.atStartOfDay(SettlementReconciliation.SETTLEMENT_ZONE)
+        return date.atStartOfDay(SettlementFile.SETTLEMENT_ZONE)
                 .toOffsetDateTime()
                 .withOffsetSameInstant(ZoneOffset.UTC);
     }```

### `java/com/pocketbank/transfer/SettlementFile.java`

```diff
--- a/interbank-service/src/main/java/com/pocketbank/transfer/SettlementFile.java
+++ b/interbank-service/src/main/java/com/pocketbank/transfer/SettlementFile.java
@@ -5,22 +5,45 @@
 import java.io.UncheckedIOException;
 import java.math.BigDecimal;
 import java.nio.charset.StandardCharsets;
+import java.nio.file.DirectoryStream;
 import java.nio.file.Files;
 import java.nio.file.Path;
 import java.time.LocalDate;
-import java.util.HashSet;
-import java.util.Set;
+import java.time.ZoneId;
 import java.util.UUID;
 
-// 상대 은행 정산 파일 규격: 머리 "H,정산일" · 완료 송금 "D,요청 번호,원 단위 금액" · 꼬리 "T,건수,합계"
+// 상대 은행 정산 파일 규격: 머리 "H,정산일" · 완료 송금 "D,요청 번호,원 단위 금액"(요청 번호 문자열 오름차순) · 꼬리 "T,건수,합계"
 final class SettlementFile {
 
+    static final String SETTLEMENT_ZONE_ID = "Asia/Seoul";
+    // 함정: 상대 은행은 요청 시각을 한국 날짜로 잘라 정산일을 정한다. 우리 송금 건도 같은 기준으로 모은다
+    static final ZoneId SETTLEMENT_ZONE = ZoneId.of(SETTLEMENT_ZONE_ID);
+
+    private static final String PREFIX = "settlement-";
+
     private SettlementFile() {}
 
+    // 검사를 통과한 파일만 이 이름으로 옮긴다
     static Path path(Path workDir, LocalDate date) {
-        return workDir.resolve("settlement-" + date + ".csv");
+        return workDir.resolve(PREFIX + date + ".csv");
     }
 
+    static Path partPath(Path workDir, LocalDate date) {
+        return workDir.resolve(PREFIX + date + ".csv.part");
+    }
+
+    // 작업 폴더의 정산 파일(받다 만 .part 포함)을 모두 지운다
+    static void deleteAll(Path workDir) throws IOException {
+        if (!Files.isDirectory(workDir)) {
+            return;
+        }
+        try (DirectoryStream<Path> files = Files.newDirectoryStream(workDir, PREFIX + "*")) {
+            for (Path file : files) {
+                Files.deleteIfExists(file);
+            }
+        }
+    }
+
     // 함정: 한 줄이라도 틀리면 파일 전체를 거절한다. 일부만 싣고 대사하면 빠진 줄이 전부 "상대에 없음"이 된다
     // 예외 메시지에는 줄 번호만 둔다. 줄 내용은 작업 실행 기록(exit_message)에 그대로 남는다
     static Summary verify(Path file, LocalDate date) {
@@ -28,7 +51,7 @@
             if (!("H," + date).equals(reader.readLine())) {
                 throw invalid(1, "header");
             }
-            Set<UUID> requestIds = new HashSet<>();
+            String previousRequestId = null;
             long count = 0;
             BigDecimal total = BigDecimal.ZERO;
             int number = 1;
@@ -46,9 +69,11 @@
                     return new Summary(count, total);
                 }
                 SettlementLine data = parse(fields, date, number);
-                if (!requestIds.add(data.requestId())) {
-                    throw invalid(number, "duplicate request id");
+                // 앞 줄과만 비교해 중복과 순서를 함께 본다. 파일이 커도 메모리가 늘지 않는다
+                if (previousRequestId != null && fields[1].compareTo(previousRequestId) <= 0) {
+                    throw invalid(number, "request id order");
                 }
+                previousRequestId = fields[1];
                 count++;
                 total = total.add(data.amount());
             }
@@ -98,13 +123,7 @@
     // 파일에 실린 완료 송금의 건수·합계(꼬리)
     record Summary(long count, BigDecimal total) {}
 
-    private static InvalidSettlementFileException invalid(int line, String reason) {
-        return new InvalidSettlementFileException("settlement file invalid line=" + line + " reason=" + reason);
+    private static IllegalStateException invalid(int line, String reason) {
+        return new IllegalStateException("settlement file invalid line=" + line + " reason=" + reason);
     }
-
-    static final class InvalidSettlementFileException extends IllegalStateException {
-        InvalidSettlementFileException(String message) {
-            super(message);
-        }
-    }
 }```

### `java/com/pocketbank/transfer/SettlementFileTasklet.java`

```diff
--- a/interbank-service/src/main/java/com/pocketbank/transfer/SettlementFileTasklet.java
+++ b/interbank-service/src/main/java/com/pocketbank/transfer/SettlementFileTasklet.java
@@ -2,41 +2,102 @@
 
 import com.pocketbank.external.ExternalBankApi;
 import java.io.IOException;
+import java.io.OutputStream;
 import java.nio.file.Files;
 import java.nio.file.Path;
+import java.nio.file.StandardCopyOption;
+import java.security.DigestOutputStream;
+import java.security.MessageDigest;
+import java.security.NoSuchAlgorithmException;
+import java.time.Clock;
 import java.time.LocalDate;
+import java.time.OffsetDateTime;
+import java.time.temporal.ChronoUnit;
+import java.util.HexFormat;
+import org.slf4j.Logger;
+import org.slf4j.LoggerFactory;
+import org.springframework.batch.core.configuration.annotation.StepScope;
 import org.springframework.batch.core.scope.context.ChunkContext;
 import org.springframework.batch.core.step.StepContribution;
 import org.springframework.batch.core.step.tasklet.Tasklet;
-import org.springframework.batch.infrastructure.item.ExecutionContext;
 import org.springframework.batch.infrastructure.repeat.RepeatStatus;
+import org.springframework.beans.factory.annotation.Value;
+import org.springframework.jdbc.core.simple.JdbcClient;
 import org.springframework.stereotype.Component;
+import org.springframework.transaction.support.TransactionTemplate;
 
-// 정산 파일을 받아 규격대로인지 검사한다. 틀리면 단계가 실패해 줄을 싣지 않는다. 꼬리 건수·합계는 비교 단계가 쓴다
+// 정산 파일을 받아 규격대로인지 검사하고, 처음 받은 파일과 같은지 해시로 확인한 뒤 싣기 단계가 읽을 이름으로 옮긴다
 @Component
+@StepScope
 class SettlementFileTasklet implements Tasklet {
 
-    static final String FILE_COUNT = "fileCount";
-    static final String FILE_TOTAL = "fileTotal";
+    private static final Logger log = LoggerFactory.getLogger(SettlementFileTasklet.class);
 
     private final ExternalBankApi externalBankApi;
     private final SettlementReconciliationProperties properties;
+    private final JdbcClient jdbcClient;
+    private final TransactionTemplate transactionTemplate;
+    private final InterbankAlerts alerts;
+    private final Clock clock;
+    private final LocalDate date;
 
-    SettlementFileTasklet(ExternalBankApi externalBankApi, SettlementReconciliationProperties properties) {
+    SettlementFileTasklet(
+            ExternalBankApi externalBankApi,
+            SettlementReconciliationProperties properties,
+            JdbcClient jdbcClient,
+            TransactionTemplate transactionTemplate,
+            InterbankAlerts alerts,
+            Clock clock,
+            @Value("#{jobParameters['" + SettlementReconciliationJobConfig.DATE_PARAMETER + "']}") LocalDate date) {
         this.externalBankApi = externalBankApi;
         this.properties = properties;
+        this.jdbcClient = jdbcClient;
+        this.transactionTemplate = transactionTemplate;
+        this.alerts = alerts;
+        this.clock = clock;
+        this.date = date;
     }
 
     @Override
-    public RepeatStatus execute(StepContribution contribution, ChunkContext chunkContext) throws IOException {
-        LocalDate date = SettlementReconciliationJobConfig.settlementDate(chunkContext);
-        Files.createDirectories(properties.workDir());
-        Path file = SettlementFile.path(properties.workDir(), date);
-        externalBankApi.downloadSettlementFile(date, file);
-        SettlementFile.Summary summary = SettlementFile.verify(file, date);
-        ExecutionContext jobContext = SettlementReconciliationJobConfig.jobContext(chunkContext);
-        jobContext.putLong(FILE_COUNT, summary.count());
-        jobContext.putString(FILE_TOTAL, summary.total().toPlainString());
+    public RepeatStatus execute(StepContribution contribution, ChunkContext chunkContext)
+            throws IOException, NoSuchAlgorithmException {
+        Path workDir = properties.workDir();
+        Files.createDirectories(workDir);
+        Path part = SettlementFile.partPath(workDir, date);
+        MessageDigest sha256 = MessageDigest.getInstance("SHA-256");
+        try (OutputStream out = new DigestOutputStream(Files.newOutputStream(part), sha256)) {
+            externalBankApi.downloadSettlementFile(
+                    date, properties.maxFileSize().toBytes(), out);
+        }
+        SettlementFile.Summary summary = SettlementFile.verify(part, date);
+        requireSameAsFirst(HexFormat.of().formatHex(sha256.digest()), summary);
+        Files.move(part, SettlementFile.path(workDir, date), StandardCopyOption.ATOMIC_MOVE);
         return RepeatStatus.FINISHED;
     }
+
+    // 정산일마다 처음 검사를 통과한 파일의 해시를 남기고 덮어쓰지 않는다
+    // 함정: 싣기는 실행 기록의 줄 위치부터 잇는다. 다시 받은 파일이 다르면 앞 파일의 줄과 섞인다
+    private void requireSameAsFirst(String sha256, SettlementFile.Summary summary) {
+        String first = transactionTemplate.execute(tx -> {
+            jdbcClient
+                    .sql("INSERT INTO settlement_files (settlement_date, sha256, line_count, total, verified_at)"
+                            + " VALUES (:date, :sha256, :count, :total, :now) ON CONFLICT (settlement_date) DO NOTHING")
+                    .param("date", date)
+                    .param("sha256", sha256)
+                    .param("count", summary.count())
+                    .param("total", summary.total())
+                    .param("now", OffsetDateTime.now(clock).truncatedTo(ChronoUnit.MICROS))
+                    .update();
+            return jdbcClient
+                    .sql("SELECT sha256 FROM settlement_files WHERE settlement_date = ?")
+                    .param(date)
+                    .query(String.class)
+                    .single();
+        });
+        if (!sha256.equals(first)) {
+            log.error("settlement file changed date={} first={} now={}", date, first, sha256);
+            alerts.reportSettlementFileChanged();
+            throw new IllegalStateException("settlement file changed date=" + date);
+        }
+    }
 }```

### `java/com/pocketbank/transfer/SettlementReconciliation.java`

```diff
--- a/interbank-service/src/main/java/com/pocketbank/transfer/SettlementReconciliation.java
+++ b/interbank-service/src/main/java/com/pocketbank/transfer/SettlementReconciliation.java
@@ -2,7 +2,6 @@
 
 import java.time.Clock;
 import java.time.LocalDate;
-import java.time.ZoneId;
 import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
 import org.slf4j.Logger;
 import org.slf4j.LoggerFactory;
@@ -16,6 +15,7 @@
 import org.springframework.batch.core.launch.JobInstanceAlreadyCompleteException;
 import org.springframework.batch.core.launch.JobOperator;
 import org.springframework.batch.core.launch.JobRestartException;
+import org.springframework.jdbc.core.simple.JdbcClient;
 import org.springframework.scheduling.annotation.Scheduled;
 import org.springframework.stereotype.Component;
 
@@ -24,15 +24,12 @@
 @Component
 class SettlementReconciliation {
 
-    static final String SETTLEMENT_ZONE_ID = "Asia/Seoul";
-    // 함정: 상대 은행은 요청 시각을 한국 날짜로 잘라 정산일을 정한다. 우리 송금 건도 같은 기준으로 모은다
-    static final ZoneId SETTLEMENT_ZONE = ZoneId.of(SETTLEMENT_ZONE_ID);
-
     private static final Logger log = LoggerFactory.getLogger(SettlementReconciliation.class);
 
     private final JobOperator jobOperator;
     private final Job settlementReconciliationJob;
     private final InterbankAlerts alerts;
+    private final JdbcClient jdbcClient;
     private final Clock clock;
     private final int lookbackDays;
 
@@ -40,21 +37,30 @@
             JobOperator jobOperator,
             Job settlementReconciliationJob,
             InterbankAlerts alerts,
+            JdbcClient jdbcClient,
             Clock clock,
             SettlementReconciliationProperties properties) {
         this.jobOperator = jobOperator;
         this.settlementReconciliationJob = settlementReconciliationJob;
         this.alerts = alerts;
+        this.jdbcClient = jdbcClient;
         this.clock = clock;
         this.lookbackDays = properties.lookbackDays();
     }
 
-    @Scheduled(cron = "${pocketbank.settlement-reconciliation.cron}", zone = SETTLEMENT_ZONE_ID)
+    @Scheduled(cron = "${pocketbank.settlement-reconciliation.cron}", zone = SettlementFile.SETTLEMENT_ZONE_ID)
     @SchedulerLock(name = "settlement-reconciliation", lockAtMostFor = "PT30M")
     void run() {
-        LocalDate today = LocalDate.now(clock.withZone(SETTLEMENT_ZONE));
+        LocalDate today = LocalDate.now(clock.withZone(SettlementFile.SETTLEMENT_ZONE));
         for (int daysAgo = lookbackDays; daysAgo >= 1; daysAgo--) {
-            reconcile(today.minusDays(daysAgo));
+            LocalDate date = today.minusDays(daysAgo);
+            try {
+                reconcile(date);
+            } catch (RuntimeException e) {
+                // 실행 기록 저장 실패처럼 작업 밖에서 난 오류. 이 정산일만 실패로 알리고 다음 정산일을 돈다
+                log.error("settlement reconciliation error date={}", date, e);
+                alerts.reportSettlementFailed();
+            }
         }
     }
 
@@ -69,7 +75,12 @@
                 alerts.reportSettlementFailed();
                 return execution.getStatus();
             }
-            int mismatches = execution.getExecutionContext().getInt(SettlementCompareTasklet.MISMATCH_COUNT);
+            // 실행 컨텍스트가 아니라 표에서 센다. 비교 단계가 끝난 뒤 컨텍스트 저장 전에 멈추면 건수가 없다
+            int mismatches = jdbcClient
+                    .sql("SELECT count(*) FROM settlement_mismatches WHERE settlement_date = ?")
+                    .param(date)
+                    .query(Integer.class)
+                    .single();
             if (mismatches > 0) {
                 log.error("settlement mismatch date={} count={}", date, mismatches);
                 alerts.reportSettlementMismatch(mismatches);```

### `java/com/pocketbank/transfer/SettlementReconciliationJobConfig.java`

```diff
--- a/interbank-service/src/main/java/com/pocketbank/transfer/SettlementReconciliationJobConfig.java
+++ b/interbank-service/src/main/java/com/pocketbank/transfer/SettlementReconciliationJobConfig.java
@@ -1,21 +1,25 @@
 package com.pocketbank.transfer;
 
+import java.io.IOException;
 import java.nio.charset.StandardCharsets;
 import java.time.LocalDate;
 import javax.sql.DataSource;
+import org.slf4j.Logger;
+import org.slf4j.LoggerFactory;
 import org.springframework.batch.core.configuration.annotation.StepScope;
 import org.springframework.batch.core.job.Job;
+import org.springframework.batch.core.job.JobExecution;
 import org.springframework.batch.core.job.builder.JobBuilder;
+import org.springframework.batch.core.listener.JobExecutionListener;
 import org.springframework.batch.core.repository.JobRepository;
-import org.springframework.batch.core.scope.context.ChunkContext;
 import org.springframework.batch.core.step.Step;
 import org.springframework.batch.core.step.builder.StepBuilder;
-import org.springframework.batch.infrastructure.item.ExecutionContext;
 import org.springframework.batch.infrastructure.item.ItemProcessor;
 import org.springframework.batch.infrastructure.item.database.JdbcBatchItemWriter;
 import org.springframework.batch.infrastructure.item.database.builder.JdbcBatchItemWriterBuilder;
 import org.springframework.batch.infrastructure.item.file.FlatFileItemReader;
 import org.springframework.batch.infrastructure.item.file.builder.FlatFileItemReaderBuilder;
+import org.springframework.batch.infrastructure.item.file.mapping.PassThroughLineMapper;
 import org.springframework.batch.infrastructure.support.transaction.ResourcelessTransactionManager;
 import org.springframework.beans.factory.annotation.Value;
 import org.springframework.boot.context.properties.EnableConfigurationProperties;
@@ -33,29 +37,38 @@
     static final String DATE_PARAMETER = "settlementDate";
     private static final int CHUNK_SIZE = 500;
 
-    static LocalDate settlementDate(ChunkContext chunkContext) {
-        return (LocalDate) chunkContext.getStepContext().getJobParameters().get(DATE_PARAMETER);
-    }
+    private static final Logger log = LoggerFactory.getLogger(SettlementReconciliationJobConfig.class);
 
-    // 단계끼리, 그리고 작업을 시작한 쪽에 값을 넘기는 실행 단위 저장소. 실행 기록에 함께 저장된다
-    static ExecutionContext jobContext(ChunkContext chunkContext) {
-        return chunkContext
-                .getStepContext()
-                .getStepExecution()
-                .getJobExecution()
-                .getExecutionContext();
-    }
-
     @Bean
     Job settlementReconciliationJob(
-            JobRepository jobRepository, Step fetchSettlementFile, Step loadSettlementLines, Step compareSettlement) {
+            JobRepository jobRepository,
+            Step fetchSettlementFile,
+            Step loadSettlementLines,
+            Step compareSettlement,
+            SettlementReconciliationProperties properties) {
         return new JobBuilder(JOB_NAME, jobRepository)
                 .start(fetchSettlementFile)
                 .next(loadSettlementLines)
                 .next(compareSettlement)
+                .listener(deleteFilesAfterJob(properties))
                 .build();
     }
 
+    // 성공·실패 모두 작업 폴더를 비운다. 강제 종료로 남은 파일(받다 만 .part 포함)도 다음 작업이 끝날 때 지워진다
+    // 대사 작업은 예약 작업 잠금으로 한 번에 하나만 돌아 다른 작업이 쓰는 파일이 아니다
+    private static JobExecutionListener deleteFilesAfterJob(SettlementReconciliationProperties properties) {
+        return new JobExecutionListener() {
+            @Override
+            public void afterJob(JobExecution jobExecution) {
+                try {
+                    SettlementFile.deleteAll(properties.workDir());
+                } catch (IOException e) {
+                    log.warn("settlement files not deleted workDir={}", properties.workDir(), e);
+                }
+            }
+        };
+    }
+
     // 함정: 상대 은행 호출을 DB 트랜잭션 안에서 하지 않는다(Resourceless). 응답을 기다리는 동안 커넥션을 쥔다
     // 함정: 다시 돌 때 이 단계도 다시 한다. 받은 파일은 재시작·다른 인스턴스에서는 없다
     @Bean
@@ -67,7 +80,7 @@
     }
 
     // 청크마다 커밋하고 읽은 줄 수를 실행 기록에 남긴다. 중간에 실패하면 다음 실행이 그 줄부터 잇는다
-    // 함정: 다시 받은 파일이 처음과 다르면 앞 파일 줄과 섞인다. 비교 단계가 실린 줄을 꼬리와 대조해 막는다
+    // 다시 받은 파일이 처음과 같은지는 받기 단계가 해시로 확인한다. 다르면 앞 파일 줄과 섞인다
     @Bean
     Step loadSettlementLines(
             JobRepository jobRepository,
@@ -103,11 +116,10 @@
                 .name("settlementFileReader")
                 .resource(new FileSystemResource(SettlementFile.path(properties.workDir(), date)))
                 .encoding(StandardCharsets.UTF_8.name())
-                .lineMapper((line, number) -> line)
+                .lineMapper(new PassThroughLineMapper())
                 .build();
     }
 
-    // 머리·꼬리 줄은 걸러 낸다(null)
     @Bean
     @StepScope
     ItemProcessor<String, SettlementLine> settlementLineProcessor(```

### `java/com/pocketbank/transfer/SettlementReconciliationProperties.java`

```diff
--- a/interbank-service/src/main/java/com/pocketbank/transfer/SettlementReconciliationProperties.java
+++ b/interbank-service/src/main/java/com/pocketbank/transfer/SettlementReconciliationProperties.java
@@ -4,11 +4,15 @@
 import jakarta.validation.constraints.NotNull;
 import java.nio.file.Path;
 import org.springframework.boot.context.properties.ConfigurationProperties;
+import org.springframework.util.unit.DataSize;
 import org.springframework.validation.annotation.Validated;
 
-// workDir: 내려받은 정산 파일을 두는 곳
+// workDir: 내려받은 정산 파일을 작업 하나 동안 두는 곳. 이 작업만 쓴다(작업이 끝나면 settlement-* 를 지운다)
 // lookbackDays: 어제부터 이만큼 거슬러 끝나지 않은 정산일을 다시 돌린다. 상대 은행이나 이 서비스가 하루 넘게 멈춰도 놓치지 않는다
+// maxFileSize: 이보다 큰 응답은 받다가 끊는다. 상한이 없으면 잘못된 응답이 디스크를 채운다
 @Validated
 @ConfigurationProperties(prefix = "pocketbank.settlement-reconciliation")
 record SettlementReconciliationProperties(
-        @NotNull Path workDir, @Min(1) int lookbackDays) {}
+        @NotNull Path workDir,
+        @Min(1) int lookbackDays,
+        @NotNull DataSize maxFileSize) {}```

### `java/com/pocketbank/external/ExternalBankApi.java`

```diff
--- a/interbank-service/src/main/java/com/pocketbank/external/ExternalBankApi.java
+++ b/interbank-service/src/main/java/com/pocketbank/external/ExternalBankApi.java
@@ -1,13 +1,11 @@
 package com.pocketbank.external;
 
 import java.io.InputStream;
+import java.io.OutputStream;
 import java.math.BigDecimal;
 import java.net.ConnectException;
 import java.net.http.HttpClient;
 import java.net.http.HttpConnectTimeoutException;
-import java.nio.file.Files;
-import java.nio.file.Path;
-import java.nio.file.StandardCopyOption;
 import java.time.Instant;
 import java.time.LocalDate;
 import java.util.UUID;
@@ -109,16 +107,24 @@
         }
     }
 
-    // 상대 은행의 그날 정산 파일을 target 에 내려받는다. 아직 없거나(404) 받지 못하면 예외를 던진다
-    // 함정: 받다가 끊긴 파일도 target 에 남는다. 꼬리(건수·합계)를 검사하기 전에는 쓰지 않는다
-    public void downloadSettlementFile(LocalDate date, Path target) {
+    // 상대 은행의 그날 정산 파일 본문을 target 에 그대로 쓴다. 아직 없거나(404)·maxBytes 를 넘거나·받다 끊기면 예외를 던진다
+    // 함정: 예외가 나도 target 에는 받은 데까지 쓰여 있다. 부르는 쪽이 검사하기 전에는 쓰지 않는다
+    public void downloadSettlementFile(LocalDate date, long maxBytes, OutputStream target) {
         restClient.get().uri("/settlements/{date}", date).exchange((request, response) -> {
             if (!response.getStatusCode().is2xxSuccessful()) {
                 throw new IllegalStateException("settlement file unavailable status="
                         + response.getStatusCode().value());
             }
             try (InputStream body = response.getBody()) {
-                Files.copy(body, target, StandardCopyOption.REPLACE_EXISTING);
+                byte[] buffer = new byte[8192];
+                long received = 0;
+                for (int read = body.read(buffer); read != -1; read = body.read(buffer)) {
+                    received += read;
+                    if (received > maxBytes) {
+                        throw new IllegalStateException("settlement file larger than " + maxBytes + " bytes");
+                    }
+                    target.write(buffer, 0, read);
+                }
             }
             return null;
         });```

### `resources/application.yml`

```diff
--- a/interbank-service/src/main/resources/application.yml
+++ b/interbank-service/src/main/resources/application.yml
@@ -94,4 +94,6 @@
     # 01:30 부터 돈다. 자정 직전 송금이 복구 작업으로 닫히기 전에 비교하면 우리 쪽 미확정을 불일치로 알린다
     cron: "0 30 1-23 * * *"
     lookback-days: 7
+    # 한 줄 약 50바이트. 하루 100만 건이 넘으면 늘린다
+    max-file-size: 50MB
     work-dir: ${POCKETBANK_SETTLEMENT_WORK_DIR:${java.io.tmpdir}/pocketbank-settlements}```

### `resources/db/migration/V5__settlement_files_and_batch_grants.sql`

```diff
--- a/interbank-service/src/main/resources/db/migration/V5__settlement_files_and_batch_grants.sql
+++ b/interbank-service/src/main/resources/db/migration/V5__settlement_files_and_batch_grants.sql
@@ -0,0 +1,16 @@
+-- 정산일마다 처음 검사를 통과한 정산 파일. 다시 받은 파일의 해시가 다르면 이어 싣지 않는다. 고치거나 지우지 않는다
+CREATE TABLE settlement_files (
+    settlement_date DATE           NOT NULL,
+    sha256          CHAR(64)       NOT NULL,
+    line_count      BIGINT         NOT NULL,
+    total           NUMERIC(19, 0) NOT NULL,
+    verified_at     TIMESTAMPTZ    NOT NULL,
+    CONSTRAINT pk_settlement_files PRIMARY KEY (settlement_date),
+    CONSTRAINT ck_settlement_files_sha256 CHECK (sha256 ~ '^[0-9a-f]{64}$'),
+    CONSTRAINT ck_settlement_files_summary CHECK (line_count >= 0 AND total >= 0)
+);
+
+GRANT SELECT, INSERT ON settlement_files TO pocketbank_interbank_app;
+
+-- Batch(spring-batch-core 6.0.6 JDBC DAO)는 작업 인스턴스·작업 파라미터를 넣기만 하고 고치지 않는다
+REVOKE UPDATE ON batch_job_instance, batch_job_execution_params FROM pocketbank_interbank_app;```

### `interbank-service/build.gradle.kts`

```diff
-    testImplementation("org.springframework.boot:spring-boot-starter-batch-jdbc-test")
```

### 테스트 변경

| 파일 | 변경 |
|---|---|
| `SettlementReconciliationTest` | 파일 생성기가 요청 번호를 문자열 순으로 정렬. 새로 넣음: 건수·합계가 같은 다른 파일 → 파일 바뀜 알림, 비교 단계 재실행 → 같은 결과, 받다 끊김 → 실패·파일 없음, 강제 종료가 남긴 파일 → 지워짐, 순서가 어긋난 파일 거절. 바꿈: 금액이 다른 파일은 해시로 막힘(알림·처음 해시 유지 확인), 재시작 테스트는 파일을 손으로 지우는 대신 "실패해도 파일이 지워졌다"를 확인, 긴 파일의 중복은 바로 앞 줄로(정렬된 파일에서 중복은 이웃한다). 지움: 실린 줄이 파일과 다르면… |
| `SettlementReconciliationRunTest` | 한 정산일에서 예상 못 한 오류가 나도 알리고 나머지를 돈다. 생성자 인자 |
| `ExternalBankApiTest` | `OutputStream`으로 받기, 상한을 넘으면 멈춤(딱 맞으면 통과) |
| `AppDbRolePrivilegeTest` | `batch_job_instance`·`batch_job_execution_params` UPDATE, `settlement_files` UPDATE·DELETE가 거절된다 |
| `InterbankAlertsTest` | 파일 바뀜 알림 |

### 검증

- 재현 → 수정: 고치기 전 13개 실패(권한 4, 정산일 하나의 오류가 나머지를 멈춤, 비교 재실행 UNIQUE 위반, 파일 남음 3, 바뀐 파일을 이어 실음 2, 순서가 어긋난 파일 통과) → 고친 뒤 통과
- 권한을 줄인 뒤(V5) 앱 계정으로 처음 실행·실패·재시작 테스트(`줄을_싣다_실패하면…이어서_끝낸다`, `파일이_아직_없으면…`, 끝난 정산일 재실행)가 통과한다. Batch가 두 표를 UPDATE하지 않는다는 근거가 여기서 확인됐다
- 돌연변이(모두 잡힘, 되돌림): 비교 `ON CONFLICT` 제거, 해시 비교 끔, 해시 덮어쓰기(`DO UPDATE`: 앱 계정 권한에서 막힘), 순서 검사 `< 0`(중복 허용, 처음엔 살아남음 → 긴 파일 테스트를 이웃 중복으로 바꿔 잡음), 순서 검사를 같음만 보게, `run()`의 예외 처리 범위 축소, 작업 끝 파일 정리 제거, 크기 상한 끔
- `./gradlew check` 종료 코드 0(spotless 포함)
- 서브 에이전트 3개(정합성·장애 / 불필요 코드 / 책임·설계) 검증 결과를 위 표로 반영. 고친 뒤 다시 돌린 검증은 없다

### 남은 작업

- 다시 받은 파일이 다르면 사람이 풀어야 한다(앱 계정은 `settlement_lines`·`settlement_files`를 지울 수 없다). 정정 파일을 자동으로 다시 실으려면 줄을 파일 해시별로 실어야 한다. DEFER
- 다운로드 전체 시간 상한이 없다(읽기 한 번에 3초만 걸린다). 확인 안 함
- 알림을 `JobExecutionListener`로 옮기기(수동 재시작을 들일 때), `verify`가 `Reader`를 받게 해 단위 테스트하기, 정산 모듈 분리: ALTERNATIVE·DEFER

## 바뀐 파일

- `nterbank-service/build.gradle.kts`
- `interbank-service/src/main/java/com/pocketbank/external/ExternalBankApi.java`
- `interbank-service/src/main/java/com/pocketbank/transfer/InterbankAlerts.java`
- `interbank-service/src/main/java/com/pocketbank/transfer/package-info.java`
- `interbank-service/src/main/resources/application.yml`
- `interbank-service/src/test/java/com/pocketbank/AppDbRolePrivilegeTest.java`
- `interbank-service/src/test/java/com/pocketbank/external/ExternalBankApiTest.java`
- `interbank-service/src/test/java/com/pocketbank/transfer/InterbankAlertsTest.java`
- `interbank-service/src/test/resources/application.properties`
- `docs/changes/21b-settlement-file-2-interbank.md` (새로)
- `interbank-service/src/main/java/com/pocketbank/transfer/SettlementCompareTasklet.java` (새로)
- `interbank-service/src/main/java/com/pocketbank/transfer/SettlementFile.java` (새로)
- `interbank-service/src/main/java/com/pocketbank/transfer/SettlementFileTasklet.java` (새로)
- `interbank-service/src/main/java/com/pocketbank/transfer/SettlementLine.java` (새로)
- `interbank-service/src/main/java/com/pocketbank/transfer/SettlementReconciliation.java` (새로)
- `interbank-service/src/main/java/com/pocketbank/transfer/SettlementReconciliationJobConfig.java` (새로)
- `interbank-service/src/main/java/com/pocketbank/transfer/SettlementReconciliationProperties.java` (새로)
- `interbank-service/src/main/resources/db/migration/V3__create_batch_metadata.sql` (새로)
- `interbank-service/src/main/resources/db/migration/V4__create_settlement_reconciliation.sql` (새로)
- `interbank-service/src/test/java/com/pocketbank/transfer/SettlementReconciliationRunTest.java` (새로)
- `interbank-service/src/test/java/com/pocketbank/transfer/SettlementReconciliationTest.java` (새로)

## 남은 작업

- 3단계: compose(대외계 → 가짜 은행 정산 파일)와 시스템 테스트로 끝에서 끝까지 연결. 가짜 은행 재시작 때 빈 파일이 정상처럼 나가는 문제(1단계 DEFER)도 여기서 막는다
- ROADMAP 8번 완료 표시는 3단계에서 한다
