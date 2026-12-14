# 레슨 21b · 정산 파일 대사 2단계 — 대외계 Spring Batch 대사 작업

- 상태: 푸시 (`0160117`). 이 문서는 푸시 뒤 실제 커밋 기준으로 다시 썼다
- 범위: interbank-service 한 모듈
- diff: `git diff 2dcb291 0160117` 그대로(테스트 코드 제외)

## 문제

송금 건마다 하는 조회로는 하루치를 묶어 봐야 보이는 차이를 못 잡는다.

- 우리는 FAILED·UNKNOWN인데 상대 은행은 완료했다
- 둘 다 완료인데 금액이 다르다
- 우리는 SUCCEEDED인데 상대 정산에는 없다
- 상대 정산에는 있는데 그날 우리 송금 건에는 없다

재현: `SettlementReconciliationTest`의 첫 테스트(네 종류 불일치 5건 + 정상 1건 + 날짜 경계 2건). 대사 작업이 없어 컴파일부터 실패 → 작업을 만든 뒤 통과.

## 결정

사용자가 정한 것:

- 불일치 처리: **기록·알림만**(돈은 움직이지 않는다)
- 구현 방식: **Spring Batch**
- 리뷰 반영(다른 세션에서): 싣기는 **청크 유지 + 해시**, 처음 검사를 통과한 파일의 SHA-256을 남기고 덮어쓰지 않음, 상대 은행의 정렬 규격으로 중복 검사, 파일 크기 상한, 강제 종료로 남은 파일도 정리, V3은 고치지 않고 V5로 권한 회수, 새 추상화를 들이지 않음

구현에서 정한 것:

| 항목 | 정한 것 | 이유 |
|---|---|---|
| 작업 구성 | 받기·검사(tasklet) → 싣기(청크 500) → 비교(tasklet, SQL) | 검사를 먼저 끝내야 깨진 파일을 한 줄도 싣지 않는다. 비교는 양쪽 전체를 맞대야 해서 SQL 하나가 가장 단순하다 |
| 작업 인스턴스 | 정산일(`settlementDate`)이 식별 파라미터 | 같은 정산일은 한 번만 끝난다. 실패한 정산일은 실패한 단계·청크부터 잇는다 |
| 실행 시각 | 01:30~23:30 매시 30분, 최근 7일 중 끝나지 않은 정산일을 오래된 날부터 | 끝난 날은 Batch가 거절한다. 01:30부터인 이유는 자정 직전 송금이 복구 작업으로 닫힐 시간을 주려는 것 |
| 정산일 기준 | 요청 시각을 한국 날짜로 자른 날 | 상대 은행 규격과 같은 기준 |
| 받기 단계 | DB 트랜잭션 없이(`ResourcelessTransactionManager`), 재시작마다 다시 받음 | 상대 응답을 기다리며 커넥션을 쥐지 않는다. 받은 파일은 재시작·다른 인스턴스에 없다 |
| 다시 받은 파일 | 처음 통과한 파일의 SHA-256과 비교, 다르면 멈추고 알림 | 싣기는 읽은 위치부터 잇는데 받기는 새로 한다. 다른 파일이면 앞 파일 줄과 섞인다 |
| 알림 | 작업이 끝난 뒤 실행기에서, 불일치 건수는 표에서 센다 | 비교 단계 안에서 알리면 커밋이 실패해도 알림이 나간다 |
| 작업 실행 기록 | 대외계 DB, Flyway V3 | 스키마는 Flyway로만 |
| 비교 SQL | `JdbcClient` | 엔티티가 없는 표, FULL OUTER JOIN |

대안:

| 방법 | 장점 | 단점 | 이번 |
|---|---|---|---|
| **Spring Batch(파일 → 표 → SQL 비교)** | 실행 기록, 같은 날 중복 실행 막기, 실패한 단계·청크부터 잇기 | 메타 표 6개, 작업 구성 코드 | 선택 |
| `@Scheduled` + 직접 루프 | 코드가 짧다 | 재시작 지점·실행 이력·중복 실행 막기를 직접 만든다 | 보류 |
| 한 트랜잭션 Tasklet으로 한 번에 싣기 | 섞여 싣는 문제가 아예 없다 | 큰 파일에서 긴 트랜잭션, 청크 재시작을 못 배운다 | 리뷰에서 검토 후 청크 유지(사용자 결정) |
| 잘못된 줄 건너뛰기(skip policy) | 나머지 줄은 대사한다 | 틀린 파일로 낸 대사 결과는 믿을 수 없다 | 제외 |

## Spring Batch 6에서 확인한 것 (jar·테스트로 확인)

- Boot 4.1.2 = Spring Batch 6.0.6. 실행 기록을 DB에 두는 자동 설정은 `spring-boot-starter-batch-jdbc`. 패키지가 바뀌었다(`core.job.Job`, `core.step.Step`, `batch.infrastructure.item.*`). 시작은 `JobOperator.start(job, parameters)`
- `spring.batch.job.enabled` 기본값은 true. 그대로 두면 앱이 뜰 때 정산일 없이 작업이 돈다
- tasklet 실행과 단계 실행 컨텍스트 저장은 한 트랜잭션이지만, 단계 COMPLETED 기록은 그 밖(`AbstractStep`)이다. 그 사이에 멈추면 단계가 다시 돈다. 처음에 "한 트랜잭션이라 다시 돌지 않는다"며 비교 SQL의 `ON CONFLICT`를 뺐는데, 틀린 판단이라 다시 넣었다
- 이 서비스 커넥션은 자동 커밋이 꺼져 있어, 트랜잭션 없이 `JdbcClient`로 넣은 행은 롤백된다. 테스트 데이터는 `TransactionTemplate` 안에서 넣는다
- Batch는 `batch_job_instance`·`batch_job_execution_params`를 고치지 않는다(V5로 UPDATE 회수 뒤 실패·재시작 테스트 통과)

## 운영 코드·설정 (git diff 2dcb291 0160117 그대로, 테스트 코드 제외)

### `interbank-service/build.gradle.kts`

**왜:** Spring Batch와 작업 실행 기록(JDBC) 스타터.

```diff
diff --git a/hyunsu/interbank-service/build.gradle.kts b/hyunsu/interbank-service/build.gradle.kts
index 2c6e5ac..f2c931b 100644
--- a/hyunsu/interbank-service/build.gradle.kts
+++ b/hyunsu/interbank-service/build.gradle.kts
@@ -7,6 +7,8 @@ dependencies {
     implementation("org.springframework.boot:spring-boot-starter-data-jpa")
     implementation("org.springframework.boot:spring-boot-starter-flyway")
     implementation("org.flywaydb:flyway-database-postgresql")
+    // 정산 파일 대사. 작업 실행 기록(JobRepository)을 이 서비스 DB 에 둔다
+    implementation("org.springframework.boot:spring-boot-starter-batch-jdbc")
     developmentOnly("org.springframework.boot:spring-boot-docker-compose")
     runtimeOnly("org.postgresql:postgresql")
     testImplementation("org.springframework.boot:spring-boot-starter-data-jpa-test")
```

### `db/migration/V3__create_batch_metadata.sql`

**왜:** Batch 작업·단계 실행 기록 표. Boot 스키마 자동 생성 대신 Flyway로 만든다. 6.0.6 스크립트와 같은 열을 프로젝트 SQL 표기로 옮겼다. 앱 계정 권한 중 두 표의 UPDATE는 V5에서 회수했다(V3은 이미 적용된 마이그레이션이라 고치지 않는다).

```diff
diff --git a/hyunsu/interbank-service/src/main/resources/db/migration/V3__create_batch_metadata.sql b/hyunsu/interbank-service/src/main/resources/db/migration/V3__create_batch_metadata.sql
new file mode 100644
index 0000000..af6702e
--- /dev/null
+++ b/hyunsu/interbank-service/src/main/resources/db/migration/V3__create_batch_metadata.sql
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

### `db/migration/V4__create_settlement_reconciliation.sql`

**왜:** 정산 줄과 불일치 기록. 불일치는 네 종류, 정산일·요청 번호마다 하나. 앱 계정은 넣고 읽기만 한다.

```diff
diff --git a/hyunsu/interbank-service/src/main/resources/db/migration/V4__create_settlement_reconciliation.sql b/hyunsu/interbank-service/src/main/resources/db/migration/V4__create_settlement_reconciliation.sql
new file mode 100644
index 0000000..bc56d73
--- /dev/null
+++ b/hyunsu/interbank-service/src/main/resources/db/migration/V4__create_settlement_reconciliation.sql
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

### `db/migration/V5__settlement_files_and_batch_grants.sql`

**왜:** 정산일마다 처음 검사를 통과한 파일의 해시·건수·합계(`settlement_files`, 넣기만). Batch가 고치지 않는 `batch_job_instance`·`batch_job_execution_params`의 UPDATE 권한 회수.

```diff
diff --git a/hyunsu/interbank-service/src/main/resources/db/migration/V5__settlement_files_and_batch_grants.sql b/hyunsu/interbank-service/src/main/resources/db/migration/V5__settlement_files_and_batch_grants.sql
new file mode 100644
index 0000000..ab70bc0
--- /dev/null
+++ b/hyunsu/interbank-service/src/main/resources/db/migration/V5__settlement_files_and_batch_grants.sql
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
+REVOKE UPDATE ON batch_job_instance, batch_job_execution_params FROM pocketbank_interbank_app;
```

### `external/ExternalBankApi.java`

**왜:** 대외계 정문에 정산 파일 내려받기. 송금·조회와 달리 실패하면 예외를 던진다(배치 단계가 실패로 남아야 다음 회차가 다시 받는다). 응답을 받으면서 크기를 세어 상한을 넘으면 끊는다.

```diff
diff --git a/hyunsu/interbank-service/src/main/java/com/pocketbank/external/ExternalBankApi.java b/hyunsu/interbank-service/src/main/java/com/pocketbank/external/ExternalBankApi.java
index a45f412..8ca4dbd 100644
--- a/hyunsu/interbank-service/src/main/java/com/pocketbank/external/ExternalBankApi.java
+++ b/hyunsu/interbank-service/src/main/java/com/pocketbank/external/ExternalBankApi.java
@@ -1,10 +1,13 @@
 package com.pocketbank.external;
 
+import java.io.InputStream;
+import java.io.OutputStream;
 import java.math.BigDecimal;
 import java.net.ConnectException;
 import java.net.http.HttpClient;
 import java.net.http.HttpConnectTimeoutException;
 import java.time.Instant;
+import java.time.LocalDate;
 import java.util.UUID;
 import org.slf4j.Logger;
 import org.slf4j.LoggerFactory;
@@ -104,6 +107,30 @@ public class ExternalBankApi {
         }
     }
 
+    // 상대 은행의 그날 정산 파일 본문을 target 에 그대로 쓴다. 아직 없거나(404)·maxBytes 를 넘거나·받다 끊기면 예외를 던진다
+    // 함정: 예외가 나도 target 에는 받은 데까지 쓰여 있다. 부르는 쪽이 검사하기 전에는 쓰지 않는다
+    public void downloadSettlementFile(LocalDate date, long maxBytes, OutputStream target) {
+        restClient.get().uri("/settlements/{date}", date).exchange((request, response) -> {
+            if (!response.getStatusCode().is2xxSuccessful()) {
+                throw new IllegalStateException("settlement file unavailable status="
+                        + response.getStatusCode().value());
+            }
+            try (InputStream body = response.getBody()) {
+                byte[] buffer = new byte[8192];
+                long received = 0;
+                for (int read = body.read(buffer); read != -1; read = body.read(buffer)) {
+                    received += read;
+                    if (received > maxBytes) {
+                        throw new IllegalStateException("settlement file larger than " + maxBytes + " bytes");
+                    }
+                    target.write(buffer, 0, read);
+                }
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

**왜:** 송금 모듈 설명에 정산 대사를 더하고, "트랜잭션을 열지 않는다"를 송금 흐름으로 좁혔다.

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

**왜:** 불일치(ERROR, 건수만), 파일 바뀜(ERROR), 작업 실패(WARNING) 알림.

```diff
diff --git a/hyunsu/interbank-service/src/main/java/com/pocketbank/transfer/InterbankAlerts.java b/hyunsu/interbank-service/src/main/java/com/pocketbank/transfer/InterbankAlerts.java
index c00055a..7c5a598 100644
--- a/hyunsu/interbank-service/src/main/java/com/pocketbank/transfer/InterbankAlerts.java
+++ b/hyunsu/interbank-service/src/main/java/com/pocketbank/transfer/InterbankAlerts.java
@@ -34,4 +34,24 @@ class InterbankAlerts {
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
+    // 다시 받은 정산 파일이 처음 검사한 파일과 다르다. 이어 싣지 않고 멈춘다. 사람이 상대 은행에 확인해야 풀린다
+    void reportSettlementFileChanged() {
+        errorReporter.reportAlert("settlement file changed", SentryLevel.ERROR, "settlement-file-changed", Map.of());
+    }
+
+    // 정산 파일을 받지 못했거나 깨졌거나 대사 작업이 실패했다. 다음 회차가 같은 정산일을 다시 돌린다
+    void reportSettlementFailed() {
+        errorReporter.reportAlert(
+                "settlement reconciliation failed", SentryLevel.WARNING, "settlement-failed", Map.of());
+    }
 }
```

### `transfer/SettlementFile.java`

**왜:** 정산 파일 규격과 검사. 한 줄이라도 틀리면 전체를 거절한다. 중복은 상대 은행의 정렬 규격(요청 번호 문자열 오름차순)을 써서 바로 앞 줄과만 비교한다. 작업 폴더 정리.

```diff
diff --git a/hyunsu/interbank-service/src/main/java/com/pocketbank/transfer/SettlementFile.java b/hyunsu/interbank-service/src/main/java/com/pocketbank/transfer/SettlementFile.java
new file mode 100644
index 0000000..c23df24
--- /dev/null
+++ b/hyunsu/interbank-service/src/main/java/com/pocketbank/transfer/SettlementFile.java
@@ -0,0 +1,129 @@
+package com.pocketbank.transfer;
+
+import java.io.BufferedReader;
+import java.io.IOException;
+import java.io.UncheckedIOException;
+import java.math.BigDecimal;
+import java.nio.charset.StandardCharsets;
+import java.nio.file.DirectoryStream;
+import java.nio.file.Files;
+import java.nio.file.Path;
+import java.time.LocalDate;
+import java.time.ZoneId;
+import java.util.UUID;
+
+// 상대 은행 정산 파일 규격: 머리 "H,정산일" · 완료 송금 "D,요청 번호,원 단위 금액"(요청 번호 문자열 오름차순) · 꼬리 "T,건수,합계"
+final class SettlementFile {
+
+    static final String SETTLEMENT_ZONE_ID = "Asia/Seoul";
+    // 함정: 상대 은행은 요청 시각을 한국 날짜로 잘라 정산일을 정한다. 우리 송금 건도 같은 기준으로 모은다
+    static final ZoneId SETTLEMENT_ZONE = ZoneId.of(SETTLEMENT_ZONE_ID);
+
+    private static final String PREFIX = "settlement-";
+
+    private SettlementFile() {}
+
+    // 검사를 통과한 파일만 이 이름으로 옮긴다
+    static Path path(Path workDir, LocalDate date) {
+        return workDir.resolve(PREFIX + date + ".csv");
+    }
+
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
+    // 함정: 한 줄이라도 틀리면 파일 전체를 거절한다. 일부만 싣고 대사하면 빠진 줄이 전부 "상대에 없음"이 된다
+    // 예외 메시지에는 줄 번호만 둔다. 줄 내용은 작업 실행 기록(exit_message)에 그대로 남는다
+    static Summary verify(Path file, LocalDate date) {
+        try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
+            if (!("H," + date).equals(reader.readLine())) {
+                throw invalid(1, "header");
+            }
+            String previousRequestId = null;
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
+                // 앞 줄과만 비교해 중복과 순서를 함께 본다. 파일이 커도 메모리가 늘지 않는다
+                if (previousRequestId != null && fields[1].compareTo(previousRequestId) <= 0) {
+                    throw invalid(number, "request id order");
+                }
+                previousRequestId = fields[1];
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
+    private static IllegalStateException invalid(int line, String reason) {
+        return new IllegalStateException("settlement file invalid line=" + line + " reason=" + reason);
+    }
+}
```

### `transfer/SettlementLine.java`

**왜:** 정산 줄 한 건.

```diff
diff --git a/hyunsu/interbank-service/src/main/java/com/pocketbank/transfer/SettlementLine.java b/hyunsu/interbank-service/src/main/java/com/pocketbank/transfer/SettlementLine.java
new file mode 100644
index 0000000..44ab088
--- /dev/null
+++ b/hyunsu/interbank-service/src/main/java/com/pocketbank/transfer/SettlementLine.java
@@ -0,0 +1,7 @@
+package com.pocketbank.transfer;
+
+import java.math.BigDecimal;
+import java.time.LocalDate;
+import java.util.UUID;
+
+record SettlementLine(LocalDate settlementDate, UUID requestId, BigDecimal amount) {}
```

### `transfer/SettlementReconciliationProperties.java`

**왜:** 파일 폴더, 거슬러 볼 날 수, 파일 크기 상한.

```diff
diff --git a/hyunsu/interbank-service/src/main/java/com/pocketbank/transfer/SettlementReconciliationProperties.java b/hyunsu/interbank-service/src/main/java/com/pocketbank/transfer/SettlementReconciliationProperties.java
new file mode 100644
index 0000000..6ff7e29
--- /dev/null
+++ b/hyunsu/interbank-service/src/main/java/com/pocketbank/transfer/SettlementReconciliationProperties.java
@@ -0,0 +1,18 @@
+package com.pocketbank.transfer;
+
+import jakarta.validation.constraints.Min;
+import jakarta.validation.constraints.NotNull;
+import java.nio.file.Path;
+import org.springframework.boot.context.properties.ConfigurationProperties;
+import org.springframework.util.unit.DataSize;
+import org.springframework.validation.annotation.Validated;
+
+// workDir: 내려받은 정산 파일을 작업 하나 동안 두는 곳. 이 작업만 쓴다(작업이 끝나면 settlement-* 를 지운다)
+// lookbackDays: 어제부터 이만큼 거슬러 끝나지 않은 정산일을 다시 돌린다. 상대 은행이나 이 서비스가 하루 넘게 멈춰도 놓치지 않는다
+// maxFileSize: 이보다 큰 응답은 받다가 끊는다. 상한이 없으면 잘못된 응답이 디스크를 채운다
+@Validated
+@ConfigurationProperties(prefix = "pocketbank.settlement-reconciliation")
+record SettlementReconciliationProperties(
+        @NotNull Path workDir,
+        @Min(1) int lookbackDays,
+        @NotNull DataSize maxFileSize) {}
```

### `transfer/SettlementFileTasklet.java`

**왜:** 받기 단계. `.part`로 받아 검사하고, 처음 통과한 파일의 SHA-256을 `settlement_files`에 남긴다. 다시 받은 파일의 해시가 다르면 이어 싣지 않고 멈춘다(`settlement-file-changed`). 같으면 최종 이름으로 원자적으로 옮긴다.

```diff
diff --git a/hyunsu/interbank-service/src/main/java/com/pocketbank/transfer/SettlementFileTasklet.java b/hyunsu/interbank-service/src/main/java/com/pocketbank/transfer/SettlementFileTasklet.java
new file mode 100644
index 0000000..9db3c67
--- /dev/null
+++ b/hyunsu/interbank-service/src/main/java/com/pocketbank/transfer/SettlementFileTasklet.java
@@ -0,0 +1,103 @@
+package com.pocketbank.transfer;
+
+import com.pocketbank.external.ExternalBankApi;
+import java.io.IOException;
+import java.io.OutputStream;
+import java.nio.file.Files;
+import java.nio.file.Path;
+import java.nio.file.StandardCopyOption;
+import java.security.DigestOutputStream;
+import java.security.MessageDigest;
+import java.security.NoSuchAlgorithmException;
+import java.time.Clock;
+import java.time.LocalDate;
+import java.time.OffsetDateTime;
+import java.time.temporal.ChronoUnit;
+import java.util.HexFormat;
+import org.slf4j.Logger;
+import org.slf4j.LoggerFactory;
+import org.springframework.batch.core.configuration.annotation.StepScope;
+import org.springframework.batch.core.scope.context.ChunkContext;
+import org.springframework.batch.core.step.StepContribution;
+import org.springframework.batch.core.step.tasklet.Tasklet;
+import org.springframework.batch.infrastructure.repeat.RepeatStatus;
+import org.springframework.beans.factory.annotation.Value;
+import org.springframework.jdbc.core.simple.JdbcClient;
+import org.springframework.stereotype.Component;
+import org.springframework.transaction.support.TransactionTemplate;
+
+// 정산 파일을 받아 규격대로인지 검사하고, 처음 받은 파일과 같은지 해시로 확인한 뒤 싣기 단계가 읽을 이름으로 옮긴다
+@Component
+@StepScope
+class SettlementFileTasklet implements Tasklet {
+
+    private static final Logger log = LoggerFactory.getLogger(SettlementFileTasklet.class);
+
+    private final ExternalBankApi externalBankApi;
+    private final SettlementReconciliationProperties properties;
+    private final JdbcClient jdbcClient;
+    private final TransactionTemplate transactionTemplate;
+    private final InterbankAlerts alerts;
+    private final Clock clock;
+    private final LocalDate date;
+
+    SettlementFileTasklet(
+            ExternalBankApi externalBankApi,
+            SettlementReconciliationProperties properties,
+            JdbcClient jdbcClient,
+            TransactionTemplate transactionTemplate,
+            InterbankAlerts alerts,
+            Clock clock,
+            @Value("#{jobParameters['" + SettlementReconciliationJobConfig.DATE_PARAMETER + "']}") LocalDate date) {
+        this.externalBankApi = externalBankApi;
+        this.properties = properties;
+        this.jdbcClient = jdbcClient;
+        this.transactionTemplate = transactionTemplate;
+        this.alerts = alerts;
+        this.clock = clock;
+        this.date = date;
+    }
+
+    @Override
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
+        return RepeatStatus.FINISHED;
+    }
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
+}
```

### `transfer/SettlementReconciliationJobConfig.java`

**왜:** 작업 구성. 받기 단계는 DB 트랜잭션 없이(Resourceless) 돌고 재시작마다 다시 받는다. 싣기 단계는 500줄 청크로 커밋하고 읽은 위치를 남긴다. 작업이 끝나면(성공·실패) 작업 폴더를 비운다.

```diff
diff --git a/hyunsu/interbank-service/src/main/java/com/pocketbank/transfer/SettlementReconciliationJobConfig.java b/hyunsu/interbank-service/src/main/java/com/pocketbank/transfer/SettlementReconciliationJobConfig.java
new file mode 100644
index 0000000..f615455
--- /dev/null
+++ b/hyunsu/interbank-service/src/main/java/com/pocketbank/transfer/SettlementReconciliationJobConfig.java
@@ -0,0 +1,142 @@
+package com.pocketbank.transfer;
+
+import java.io.IOException;
+import java.nio.charset.StandardCharsets;
+import java.time.LocalDate;
+import javax.sql.DataSource;
+import org.slf4j.Logger;
+import org.slf4j.LoggerFactory;
+import org.springframework.batch.core.configuration.annotation.StepScope;
+import org.springframework.batch.core.job.Job;
+import org.springframework.batch.core.job.JobExecution;
+import org.springframework.batch.core.job.builder.JobBuilder;
+import org.springframework.batch.core.listener.JobExecutionListener;
+import org.springframework.batch.core.repository.JobRepository;
+import org.springframework.batch.core.step.Step;
+import org.springframework.batch.core.step.builder.StepBuilder;
+import org.springframework.batch.infrastructure.item.ItemProcessor;
+import org.springframework.batch.infrastructure.item.database.JdbcBatchItemWriter;
+import org.springframework.batch.infrastructure.item.database.builder.JdbcBatchItemWriterBuilder;
+import org.springframework.batch.infrastructure.item.file.FlatFileItemReader;
+import org.springframework.batch.infrastructure.item.file.builder.FlatFileItemReaderBuilder;
+import org.springframework.batch.infrastructure.item.file.mapping.PassThroughLineMapper;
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
+    private static final Logger log = LoggerFactory.getLogger(SettlementReconciliationJobConfig.class);
+
+    @Bean
+    Job settlementReconciliationJob(
+            JobRepository jobRepository,
+            Step fetchSettlementFile,
+            Step loadSettlementLines,
+            Step compareSettlement,
+            SettlementReconciliationProperties properties) {
+        return new JobBuilder(JOB_NAME, jobRepository)
+                .start(fetchSettlementFile)
+                .next(loadSettlementLines)
+                .next(compareSettlement)
+                .listener(deleteFilesAfterJob(properties))
+                .build();
+    }
+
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
+    // 다시 받은 파일이 처음과 같은지는 받기 단계가 해시로 확인한다. 다르면 앞 파일 줄과 섞인다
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
+                .lineMapper(new PassThroughLineMapper())
+                .build();
+    }
+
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

### `transfer/SettlementCompareTasklet.java`

**왜:** 비교 단계. 그날 우리 송금 건(요청 시각의 한국 날짜)과 그날 정산 줄을 FULL OUTER JOIN 해 다른 것만 넣는다. `ON CONFLICT DO NOTHING`: 이 INSERT의 커밋과 단계 COMPLETED 기록은 다른 트랜잭션이라, 그 사이에 멈추면 이 단계가 다시 돈다.

```diff
diff --git a/hyunsu/interbank-service/src/main/java/com/pocketbank/transfer/SettlementCompareTasklet.java b/hyunsu/interbank-service/src/main/java/com/pocketbank/transfer/SettlementCompareTasklet.java
new file mode 100644
index 0000000..d573d87
--- /dev/null
+++ b/hyunsu/interbank-service/src/main/java/com/pocketbank/transfer/SettlementCompareTasklet.java
@@ -0,0 +1,79 @@
+package com.pocketbank.transfer;
+
+import java.time.Clock;
+import java.time.LocalDate;
+import java.time.OffsetDateTime;
+import java.time.ZoneOffset;
+import java.time.temporal.ChronoUnit;
+import org.springframework.batch.core.configuration.annotation.StepScope;
+import org.springframework.batch.core.scope.context.ChunkContext;
+import org.springframework.batch.core.step.StepContribution;
+import org.springframework.batch.core.step.tasklet.Tasklet;
+import org.springframework.batch.infrastructure.repeat.RepeatStatus;
+import org.springframework.beans.factory.annotation.Value;
+import org.springframework.jdbc.core.simple.JdbcClient;
+import org.springframework.stereotype.Component;
+
+// 그날 정산 줄과 그날 우리 송금 건을 맞대어 다른 것을 settlement_mismatches 에 쌓는다. 알림은 작업이 끝난 뒤 보낸다
+// 대사 표는 엔티티가 없고 양쪽 전체 비교(FULL OUTER JOIN)라 순수 SQL(JdbcClient)로 쓴다
+@Component
+@StepScope
+class SettlementCompareTasklet implements Tasklet {
+
+    // 함정: 다시 돌아도 같은 결과여야 한다(ON CONFLICT). 이 INSERT 와 단계 완료 기록은 다른 트랜잭션이라 그 사이에 멈추면 이 단계가 다시 돈다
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
+            ON CONFLICT (settlement_date, request_id) DO NOTHING
+            """;
+
+    private final JdbcClient jdbcClient;
+    private final Clock clock;
+    private final LocalDate date;
+
+    SettlementCompareTasklet(
+            JdbcClient jdbcClient,
+            Clock clock,
+            @Value("#{jobParameters['" + SettlementReconciliationJobConfig.DATE_PARAMETER + "']}") LocalDate date) {
+        this.jdbcClient = jdbcClient;
+        this.clock = clock;
+        this.date = date;
+    }
+
+    @Override
+    public RepeatStatus execute(StepContribution contribution, ChunkContext chunkContext) {
+        jdbcClient
+                .sql(INSERT_MISMATCHES)
+                .param("date", date)
+                .param("dayStart", dayStart(date))
+                .param("dayEnd", dayStart(date.plusDays(1)))
+                .param("now", OffsetDateTime.now(clock).truncatedTo(ChronoUnit.MICROS))
+                .update();
+        return RepeatStatus.FINISHED;
+    }
+
+    private static OffsetDateTime dayStart(LocalDate date) {
+        return date.atStartOfDay(SettlementFile.SETTLEMENT_ZONE)
+                .toOffsetDateTime()
+                .withOffsetSameInstant(ZoneOffset.UTC);
+    }
+}
```

### `transfer/SettlementReconciliation.java`

**왜:** 예약 실행. 01:30~23:30 매시 30분에 최근 7일 중 끝나지 않은 정산일을 오래된 날부터 돌린다. 완료되면 `settlement_mismatches`에서 건수를 세어 알린다. 실행 중으로 남은 정산일(도중에 죽은 실행)도 알린다. 정산일 하나에서 난 예상 못 한 오류는 그날만 실패로 알리고 다음 날로 간다.

```diff
diff --git a/hyunsu/interbank-service/src/main/java/com/pocketbank/transfer/SettlementReconciliation.java b/hyunsu/interbank-service/src/main/java/com/pocketbank/transfer/SettlementReconciliation.java
new file mode 100644
index 0000000..c4307c1
--- /dev/null
+++ b/hyunsu/interbank-service/src/main/java/com/pocketbank/transfer/SettlementReconciliation.java
@@ -0,0 +1,105 @@
+package com.pocketbank.transfer;
+
+import java.time.Clock;
+import java.time.LocalDate;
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
+import org.springframework.jdbc.core.simple.JdbcClient;
+import org.springframework.scheduling.annotation.Scheduled;
+import org.springframework.stereotype.Component;
+
+// 끝나지 않은 최근 정산일의 정산 파일 대사를 오래된 날부터 돌린다. 끝난 정산일은 Spring Batch 가 다시 돌리지 않는다
+// 실패한 정산일은 같은 정산일로 다시 시작하면 실패한 단계부터 잇는다
+@Component
+class SettlementReconciliation {
+
+    private static final Logger log = LoggerFactory.getLogger(SettlementReconciliation.class);
+
+    private final JobOperator jobOperator;
+    private final Job settlementReconciliationJob;
+    private final InterbankAlerts alerts;
+    private final JdbcClient jdbcClient;
+    private final Clock clock;
+    private final int lookbackDays;
+
+    SettlementReconciliation(
+            JobOperator jobOperator,
+            Job settlementReconciliationJob,
+            InterbankAlerts alerts,
+            JdbcClient jdbcClient,
+            Clock clock,
+            SettlementReconciliationProperties properties) {
+        this.jobOperator = jobOperator;
+        this.settlementReconciliationJob = settlementReconciliationJob;
+        this.alerts = alerts;
+        this.jdbcClient = jdbcClient;
+        this.clock = clock;
+        this.lookbackDays = properties.lookbackDays();
+    }
+
+    @Scheduled(cron = "${pocketbank.settlement-reconciliation.cron}", zone = SettlementFile.SETTLEMENT_ZONE_ID)
+    @SchedulerLock(name = "settlement-reconciliation", lockAtMostFor = "PT30M")
+    void run() {
+        LocalDate today = LocalDate.now(clock.withZone(SettlementFile.SETTLEMENT_ZONE));
+        for (int daysAgo = lookbackDays; daysAgo >= 1; daysAgo--) {
+            LocalDate date = today.minusDays(daysAgo);
+            try {
+                reconcile(date);
+            } catch (RuntimeException e) {
+                // 실행 기록 저장 실패처럼 작업 밖에서 난 오류. 이 정산일만 실패로 알리고 다음 정산일을 돈다
+                log.error("settlement reconciliation error date={}", date, e);
+                alerts.reportSettlementFailed();
+            }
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
+            // 실행 컨텍스트가 아니라 표에서 센다. 비교 단계가 끝난 뒤 컨텍스트 저장 전에 멈추면 건수가 없다
+            int mismatches = jdbcClient
+                    .sql("SELECT count(*) FROM settlement_mismatches WHERE settlement_date = ?")
+                    .param(date)
+                    .query(Integer.class)
+                    .single();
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

### `application.yml`

**왜:** 앱이 뜰 때 Batch 작업 자동 실행을 끈다. 실행 주기, 거슬러 볼 날 수, 크기 상한, 파일 폴더.

```diff
diff --git a/hyunsu/interbank-service/src/main/resources/application.yml b/hyunsu/interbank-service/src/main/resources/application.yml
index e2f3232..d3df584 100644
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
 
@@ -84,3 +89,11 @@ pocketbank:
     cron: "0 30 3 * * *"
     # 이보다 오래 묶인 보류만 본다. 송금은 수동 확인 전까지 30분 안에 닫힌다
     min-age: 1h
+  settlement-reconciliation:
+    # 정산 파일 대사(한국 시간). 매시 돌지만 끝난 정산일은 다시 돌지 않고, 실패한 정산일은 다음 시각에 다시 받는다. "-" 면 끈다
+    # 01:30 부터 돈다. 자정 직전 송금이 복구 작업으로 닫히기 전에 비교하면 우리 쪽 미확정을 불일치로 알린다
+    cron: "0 30 1-23 * * *"
+    lookback-days: 7
+    # 한 줄 약 50바이트. 하루 100만 건이 넘으면 늘린다
+    max-file-size: 50MB
+    work-dir: ${POCKETBANK_SETTLEMENT_WORK_DIR:${java.io.tmpdir}/pocketbank-settlements}
```

## 테스트

| 테스트 | 확인하는 것 |
|---|---|
| `SettlementReconciliationTest` 파일과_다른_송금만_종류별로_기록하고_건수를_한_번_알린다 | 네 종류 불일치, 정상 건 제외, 한국 날짜 경계, 알림 1번에 건수 5 |
| 〃 모두_맞으면_알리지_않는다 | `700.0` = `700`, 파일에 없는 FAILED는 불일치가 아니다 |
| 〃 끝난_정산일은_다시_돌리지_않는다 | 두 번째 실행은 파일을 받지 않고 알림도 없다 |
| 〃 파일이_아직_없으면_실패로_알리고_다음_회차에_이어서_끝낸다 | 404 → FAILED·알림, 다시 시작 → 완료 |
| 〃 줄을_싣다_실패하면_다음_회차가_파일을_다시_받아_실린_줄_다음부터_이어서_끝낸다 | 601줄, 두 번째 청크에서 락 대기 상한으로 실패 → 499줄 → 이어서 601줄 |
| 〃 이어_싣는_사이_… 다른 파일을 내면_싣지_않고_파일이_바뀌었다고_알린다 (2개) | 금액이 다른 파일, 건수·합계가 같은 다른 파일 → 해시로 멈춤, 처음 해시 유지 |
| 〃 비교_단계가_다시_돌아도_같은_결과로_끝난다 | `ON CONFLICT` |
| 〃 받다_끊기면… / 강제_종료된_실행이_남긴_파일은… | 실패·파일 정리 |
| 〃 꼬리가_맞지_않거나_줄이_깨진_파일은… / 청크보다_긴_파일도… | 규격 위반은 한 줄도 싣지 않음. 순서·중복·자릿수는 601줄 파일로 확인 |
| `SettlementReconciliationRunTest` | 한국 날짜로 어제부터 오래된 날 순서, 실행 중으로 남은 날 알림, 한 날의 예상 못 한 오류가 나머지를 막지 않음 |
| `ExternalBankApiTest` | 내려받기, 404 예외, 크기 상한 경계 |
| `InterbankAlertsTest` | 알림 3개의 수준·fingerprint |
| `AppDbRolePrivilegeTest` | 대사 기록·정산 줄·정산 파일 표를 고치거나 지우지 못함, Batch 두 표 UPDATE 회수 |

## 검증

- 재현: 첫 테스트 실패(작업 없음) → 통과
- 돌연변이: 처음 구현 30개 모두 잡힘. 리뷰 반영 뒤 `ON CONFLICT` 제거·해시 비교 끔·해시 덮어쓰기·순서 검사 완화·예외 처리 범위 축소·파일 정리 제거·크기 상한 끔도 잡힘
- 푸시할 때 `./gradlew check` 종료 코드 0

## 검토 이력

1. 처음 구현 뒤 비판 에이전트 2개: MUST FIX 2(실행 중으로 남은 정산일이 알림 없이 막힘, "어제"만 돌림) 고침. 다시 받은 파일 섞임, 커밋 전 알림, 00:30 오탐, 테스트 공백 고침
2. 다른 세션의 리뷰(에이전트 3개 → 사용자 선택): 비교 재실행 UNIQUE 위반(`ON CONFLICT` 복원), 실행 컨텍스트 대신 표에서 건수, 정산일별 예외 격리, 해시 확인, `.part`+원자적 이동, 정렬 규격 중복 검사, 크기 상한, Tasklet `@StepScope`, V5 권한 회수, 불필요 코드 삭제
3. 푸시 뒤 이 세션의 검토(비판 에이전트 2개): 이 문서가 커밋과 맞지 않던 것(빠진 diff, 파일 목록, 닫히지 않은 코드 블록, 틀린 서술)을 이 문서로 바로잡았다. 코드에서 나온 것은 `21b-settlement-file-2b-review.md`

## 바뀐 파일

- `interbank-service/build.gradle.kts`
- `interbank-service/src/main/resources/db/migration/V3__create_batch_metadata.sql`
- `interbank-service/src/main/resources/db/migration/V4__create_settlement_reconciliation.sql`
- `interbank-service/src/main/resources/db/migration/V5__settlement_files_and_batch_grants.sql`
- `interbank-service/src/main/java/com/pocketbank/external/ExternalBankApi.java`
- `interbank-service/src/main/java/com/pocketbank/transfer/package-info.java`
- `interbank-service/src/main/java/com/pocketbank/transfer/InterbankAlerts.java`
- `interbank-service/src/main/java/com/pocketbank/transfer/SettlementFile.java`
- `interbank-service/src/main/java/com/pocketbank/transfer/SettlementLine.java`
- `interbank-service/src/main/java/com/pocketbank/transfer/SettlementReconciliationProperties.java`
- `interbank-service/src/main/java/com/pocketbank/transfer/SettlementFileTasklet.java`
- `interbank-service/src/main/java/com/pocketbank/transfer/SettlementReconciliationJobConfig.java`
- `interbank-service/src/main/java/com/pocketbank/transfer/SettlementCompareTasklet.java`
- `interbank-service/src/main/java/com/pocketbank/transfer/SettlementReconciliation.java`
- `interbank-service/src/main/resources/application.yml`
- 테스트: `AppDbRolePrivilegeTest.java`, `ExternalBankApiTest.java`, `InterbankAlertsTest.java`, `SettlementReconciliationRunTest.java`(새로), `SettlementReconciliationTest.java`(새로), `src/test/resources/application.properties`
- `docs/changes/21b-settlement-file-2-interbank.md`(새로)

## 남은 작업

- 410(상대 은행이 기록을 잃음)을 일반 실패와 같이 다뤄 7일 동안 매시 알린다 → 다음 단계
- 7일 안에 끝나지 못한 정산일은 마지막 알림 없이 대상에서 빠진다(DEFER)
- 그날 송금을 찾는 인덱스가 없다(레슨 26에서 측정)
