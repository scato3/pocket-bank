# 레슨 21b · 정산 파일 대사 4단계 — 상대 은행이 기록을 잃은 날 처리

- 상태: 푸시
- 범위: interbank-service 한 모듈 (+ ROADMAP)
- 시작분: 작업 보관함 `stash@{0}`(예외 클래스와 테스트 3개)를 적용해 지금 다운로드 규격(`OutputStream`)에 맞췄다

## 문제

3단계에서 가짜 은행은 기록을 잃은 날에 410 `RECORDS_LOST`를 준다. 대외계는 이를 다른 실패와 똑같이 다뤘다. 작업이 FAILED로 끝나 매시 다시 받고, 최근 7일 동안 하루 23번 실패 알림(WARNING)이 나갔다. 다시 받아도 그날 기록은 돌아오지 않는다.

재현: 아래 테스트를 먼저 쓰고 돌려 2개 실패 → 고친 뒤 통과.

## 결정

- 410 + 본문 `RECORDS_LOST`만 "기록을 잃음"으로 본다. 본문 없는 410은 지금처럼 실패(다음 회차에 다시 받음)
- 그날은 **대사 불가**로 끝낸다. 받기 단계 종료 코드 `RECORDS_LOST` → 싣기·비교 없이 작업을 COMPLETED로 끝내고 작업 종료 코드도 `RECORDS_LOST`로 남긴다. 새 표를 만들지 않고 Batch 실행 기록(`batch_job_execution.exit_code`)이 그 기록이다
- 완료된 작업 인스턴스는 Batch가 다시 돌리지 않아 다시 받지 않고 알림도 한 번이다(`JobInstanceAlreadyCompleteException`)
- 알림은 새 `settlement-records-lost`(ERROR). 사람이 상대 은행과 따로 맞춰야 하는 날이다
- 싣기가 중간에 실패한 뒤 410이 오면 실린 줄은 지우지 않고 남긴 채 대사 불가로 끝낸다. 비교는 돌지 않아 불일치로 기록되지 않는다(앱 계정은 `settlement_lines`를 지울 권한이 없다)

## 운영 코드 (git diff 그대로, 테스트 코드 제외)

### `external/SettlementRecordsLostException.java` (새 파일)

**왜:** 받기 단계가 "기록을 잃음"만 골라 잡아야 한다. 다른 다운로드 실패(404·크기 초과·끊김)는 지금처럼 실패로 끝나야 한다.

```java
package com.pocketbank.external;

// 상대 은행이 그 정산일 기록을 잃어 정산 파일을 줄 수 없다고 답했다(410 RECORDS_LOST). 다시 받아도 바뀌지 않는다
public class SettlementRecordsLostException extends IllegalStateException {

    SettlementRecordsLostException() {
        super("settlement records lost by the bank");
    }
}
```

### `external/ExternalBankApi.java`

**왜:** 410이면 본문을 조금(13바이트)만 읽어 규격 본문인지 본다. 410 상태만으로는 상대 은행이 준 응답인지 모른다. 잘못 판정하면 그날을 다시 받지 않게 되므로 본문까지 맞아야 한다.

```diff
diff --git a/hyunsu/interbank-service/src/main/java/com/pocketbank/external/ExternalBankApi.java b/hyunsu/interbank-service/src/main/java/com/pocketbank/external/ExternalBankApi.java
index 8ca4dbd..1d6ace5 100644
--- a/hyunsu/interbank-service/src/main/java/com/pocketbank/external/ExternalBankApi.java
+++ b/hyunsu/interbank-service/src/main/java/com/pocketbank/external/ExternalBankApi.java
@@ -1,17 +1,20 @@
 package com.pocketbank.external;
 
+import java.io.IOException;
 import java.io.InputStream;
 import java.io.OutputStream;
 import java.math.BigDecimal;
 import java.net.ConnectException;
 import java.net.http.HttpClient;
 import java.net.http.HttpConnectTimeoutException;
+import java.nio.charset.StandardCharsets;
 import java.time.Instant;
 import java.time.LocalDate;
 import java.util.UUID;
 import org.slf4j.Logger;
 import org.slf4j.LoggerFactory;
 import org.springframework.boot.context.properties.EnableConfigurationProperties;
+import org.springframework.http.HttpStatus;
 import org.springframework.http.client.JdkClientHttpRequestFactory;
 import org.springframework.stereotype.Component;
 import org.springframework.web.client.HttpClientErrorException;
@@ -27,6 +30,7 @@ import org.springframework.web.client.RestClientResponseException;
 public class ExternalBankApi {
 
     private static final Logger log = LoggerFactory.getLogger(ExternalBankApi.class);
+    private static final String RECORDS_LOST = "RECORDS_LOST";
 
     private final RestClient restClient;
 
@@ -108,9 +112,13 @@ public class ExternalBankApi {
     }
 
     // 상대 은행의 그날 정산 파일 본문을 target 에 그대로 쓴다. 아직 없거나(404)·maxBytes 를 넘거나·받다 끊기면 예외를 던진다
+    // 상대가 그날 기록을 잃었다고 답하면(410 RECORDS_LOST) SettlementRecordsLostException
     // 함정: 예외가 나도 target 에는 받은 데까지 쓰여 있다. 부르는 쪽이 검사하기 전에는 쓰지 않는다
     public void downloadSettlementFile(LocalDate date, long maxBytes, OutputStream target) {
         restClient.get().uri("/settlements/{date}", date).exchange((request, response) -> {
+            if (response.getStatusCode().isSameCodeAs(HttpStatus.GONE) && recordsLost(response.getBody())) {
+                throw new SettlementRecordsLostException();
+            }
             if (!response.getStatusCode().is2xxSuccessful()) {
                 throw new IllegalStateException("settlement file unavailable status="
                         + response.getStatusCode().value());
@@ -131,6 +139,13 @@ public class ExternalBankApi {
         log.info("settlement file downloaded date={}", date);
     }
 
+    // 410 상태만으로는 상대 은행 규격 응답인지 모른다. 규격 본문이 있을 때만 기록을 잃은 것으로 본다(다시 받지 않게 된다)
+    private static boolean recordsLost(InputStream body) throws IOException {
+        try (body) {
+            return RECORDS_LOST.equals(new String(body.readNBytes(RECORDS_LOST.length() + 1), StandardCharsets.UTF_8));
+        }
+    }
+
     private static boolean isBankNotFound(HttpClientErrorException.NotFound e) {
         try {
             BankResponse body = e.getResponseBodyAs(BankResponse.class);
```

### `transfer/SettlementFileTasklet.java`

**왜:** 예외로 단계를 실패시키지 않고 종료 코드 `RECORDS_LOST`로 끝낸다. 실패로 끝내면 매시 다시 받는다. 받다 만 `.part`는 작업 뒤 리스너가 지운다.

```diff
diff --git a/hyunsu/interbank-service/src/main/java/com/pocketbank/transfer/SettlementFileTasklet.java b/hyunsu/interbank-service/src/main/java/com/pocketbank/transfer/SettlementFileTasklet.java
index f6a06c5..6671c43 100644
--- a/hyunsu/interbank-service/src/main/java/com/pocketbank/transfer/SettlementFileTasklet.java
+++ b/hyunsu/interbank-service/src/main/java/com/pocketbank/transfer/SettlementFileTasklet.java
@@ -1,6 +1,7 @@
 package com.pocketbank.transfer;
 
 import com.pocketbank.external.ExternalBankApi;
+import com.pocketbank.external.SettlementRecordsLostException;
 import java.io.IOException;
 import java.io.OutputStream;
 import java.nio.file.Files;
@@ -72,6 +73,11 @@ class SettlementFileTasklet implements Tasklet {
         try (OutputStream out = Files.newOutputStream(part)) {
             externalBankApi.downloadSettlementFile(
                     date, properties.maxFileSize().toBytes(), out);
+        } catch (SettlementRecordsLostException e) {
+            // 함정: 다시 받아도 그날 기록은 돌아오지 않는다. 실패로 끝내면 매시 다시 받고 며칠 동안 실패 알림이 반복된다
+            log.error("settlement records lost by the bank date={}", date);
+            contribution.setExitStatus(SettlementReconciliationJobConfig.RECORDS_LOST);
+            return RepeatStatus.FINISHED;
         }
         SettlementFile.Summary summary = SettlementFile.verify(part, date);
         requireSameAsFirst(summary);
```

### `transfer/SettlementReconciliationJobConfig.java`

**왜:** 받기 단계 종료 코드로 갈라진다. `RECORDS_LOST`면 작업을 끝내고(`end(code)`: BatchStatus는 COMPLETED, 작업 종료 코드는 `RECORDS_LOST`), COMPLETED일 때만 싣기로 간다. `on("*")`로 두면 받기가 FAILED여도 싣기로 넘어가 FAILED 전이가 붙지 않는다(`FlowBuilder.addDanglingEndStates`). 돌연변이로 확인했다.

```diff
diff --git a/hyunsu/interbank-service/src/main/java/com/pocketbank/transfer/SettlementReconciliationJobConfig.java b/hyunsu/interbank-service/src/main/java/com/pocketbank/transfer/SettlementReconciliationJobConfig.java
index 4d75ebf..c0dce07 100644
--- a/hyunsu/interbank-service/src/main/java/com/pocketbank/transfer/SettlementReconciliationJobConfig.java
+++ b/hyunsu/interbank-service/src/main/java/com/pocketbank/transfer/SettlementReconciliationJobConfig.java
@@ -6,6 +6,7 @@ import java.time.LocalDate;
 import javax.sql.DataSource;
 import org.slf4j.Logger;
 import org.slf4j.LoggerFactory;
+import org.springframework.batch.core.ExitStatus;
 import org.springframework.batch.core.configuration.annotation.StepScope;
 import org.springframework.batch.core.job.Job;
 import org.springframework.batch.core.job.JobExecution;
@@ -36,6 +37,8 @@ class SettlementReconciliationJobConfig {
     static final String JOB_NAME = "settlementReconciliation";
     static final String DATE_PARAMETER = "settlementDate";
     static final String LOAD_STEP = "loadSettlementLines";
+    // 상대 은행이 그날 기록을 잃었다. 싣기·비교 없이 작업을 COMPLETED 로 끝내 그 정산일을 다시 돌리지 않고, 작업 종료 코드로 남긴다
+    static final ExitStatus RECORDS_LOST = new ExitStatus("RECORDS_LOST");
     private static final int CHUNK_SIZE = 500;
 
     private static final Logger log = LoggerFactory.getLogger(SettlementReconciliationJobConfig.class);
@@ -49,8 +52,14 @@ class SettlementReconciliationJobConfig {
             SettlementReconciliationProperties properties) {
         return new JobBuilder(JOB_NAME, jobRepository)
                 .start(fetchSettlementFile)
-                .next(loadSettlementLines)
+                .on(RECORDS_LOST.getExitCode())
+                .end(RECORDS_LOST.getExitCode())
+                // 함정: "*" 로 두면 받기가 실패(FAILED)해도 싣기로 넘어간다
+                .from(fetchSettlementFile)
+                .on(ExitStatus.COMPLETED.getExitCode())
+                .to(loadSettlementLines)
                 .next(compareSettlement)
+                .end()
                 .listener(deleteFilesAfterJob(properties))
                 .build();
     }
```

### `transfer/SettlementReconciliation.java`

**왜:** 작업 종료 코드가 `RECORDS_LOST`면 불일치를 세지 않고 "기록을 잃음" 알림을 보낸다.

```diff
diff --git a/hyunsu/interbank-service/src/main/java/com/pocketbank/transfer/SettlementReconciliation.java b/hyunsu/interbank-service/src/main/java/com/pocketbank/transfer/SettlementReconciliation.java
index a61e106..7a6489d 100644
--- a/hyunsu/interbank-service/src/main/java/com/pocketbank/transfer/SettlementReconciliation.java
+++ b/hyunsu/interbank-service/src/main/java/com/pocketbank/transfer/SettlementReconciliation.java
@@ -75,6 +75,13 @@ class SettlementReconciliation {
                 alerts.reportSettlementFailed();
                 return execution.getStatus();
             }
+            if (execution
+                    .getExitStatus()
+                    .getExitCode()
+                    .equals(SettlementReconciliationJobConfig.RECORDS_LOST.getExitCode())) {
+                alerts.reportSettlementRecordsLost();
+                return BatchStatus.COMPLETED;
+            }
             int mismatches = jdbcClient
                     .sql("SELECT count(*) FROM settlement_mismatches WHERE settlement_date = ?")
                     .param(date)
```

### `transfer/InterbankAlerts.java`

```diff
diff --git a/hyunsu/interbank-service/src/main/java/com/pocketbank/transfer/InterbankAlerts.java b/hyunsu/interbank-service/src/main/java/com/pocketbank/transfer/InterbankAlerts.java
index 7c5a598..ee540a2 100644
--- a/hyunsu/interbank-service/src/main/java/com/pocketbank/transfer/InterbankAlerts.java
+++ b/hyunsu/interbank-service/src/main/java/com/pocketbank/transfer/InterbankAlerts.java
@@ -49,6 +49,11 @@ class InterbankAlerts {
         errorReporter.reportAlert("settlement file changed", SentryLevel.ERROR, "settlement-file-changed", Map.of());
     }
 
+    // 상대 은행이 그 정산일 기록을 잃어 대사할 수 없다. 다시 받지 않는다. 사람이 상대 은행과 따로 맞춰야 한다
+    void reportSettlementRecordsLost() {
+        errorReporter.reportAlert("settlement records lost", SentryLevel.ERROR, "settlement-records-lost", Map.of());
+    }
+
     // 정산 파일을 받지 못했거나 깨졌거나 대사 작업이 실패했다. 다음 회차가 같은 정산일을 다시 돌린다
     void reportSettlementFailed() {
         errorReporter.reportAlert(
```

## 테스트

| 테스트 | 변경 |
|---|---|
| `SettlementReconciliationTest` 상대_은행이_기록을_잃은_날은_대사_불가로_한_번만_알리고_다시_받지_않는다 | 추가(보관함). 두 번 돌려도 요청 1번·알림 1번, 실패·불일치 알림 없음, 실린 줄 0 |
| `SettlementReconciliationTest` 줄을_싣다_실패한_뒤_상대가_기록을_잃으면_실린_줄은_남기고_대사_불가로_끝낸다 | 추가. 499줄 실린 뒤 410 → COMPLETED, 알림, 줄 499 그대로, 불일치 없음 |
| `SettlementReconciliationTest` 본문_없는_410은_기록을_잃은_것으로_보지_않고_실패로_알린다 | 추가(보관함) |
| `ExternalBankApiTest` 상대_은행이_기록을_잃었다고_답하면_따로_알아볼_수_있는_예외 | 추가(보관함). `OutputStream` 규격에 맞춤 |
| `InterbankAlertsTest` 상대_은행이_정산_기록을_잃은_날은_ERROR로_보낸다 | 추가(보관함) |

## 검증

- 재현: 고치기 전 2개 실패(`ExternalBankApiTest` 410 예외, `SettlementReconciliationTest` 한 번만 알림) → 고친 뒤 통과. 본문 없는 410 테스트는 처음부터 통과(지금 동작을 고정)
- 돌연변이 3개 모두 잡힘: 흐름 `on("*")`(2개 실패), 본문 확인 제거(2개 실패), `end(code)` → `end()`(2개 실패)
- 비판 에이전트 2개: MUST FIX 없음. 반영한 것 — 작업 종료 코드로 남기기(`end(code)`), 410 본문 확인 함정 주석을 사실대로 고침, "싣다 실패한 뒤 410" 경로 테스트
- `./gradlew check`: 종료 코드 0

## 검토 결과

- **SHOULD IMPROVE (고침)**: 처음엔 `end()`로 끝내고 단계 기록을 훑어 판단했다. 작업 실행 기록만 보면 정상 대사와 구분되지 않았다 → `end(code)`
- **DEFER**: 알림은 작업이 COMPLETED로 저장된 뒤 실행기에서 보낸다. 그 사이 프로세스가 죽으면 그날 알림은 다시 오지 않는다(작업 종료 코드와 ERROR 로그는 남음). 불일치 알림도 같은 구조라 함께 고친다
- **DEFER**: 알림에 정산일 태그가 없다. 어느 날인지는 로그에만 있다. 다른 정산 알림과 함께 붙인다
- **ALTERNATIVE**: 예외 대신 다운로드 결과 값(`DOWNLOADED`/`RECORDS_LOST`)을 돌려줄 수 있다. 잡는 곳이 한 곳이고 다른 다운로드 실패가 모두 예외라 예외로 맞췄다
- **KEEP**: 본문은 정확히 `RECORDS_LOST`만 받는다. 줄바꿈·JSON 본문은 일반 실패가 된다. 가짜 은행이 이 본문을 주고, 실제 상대 은행 규격은 확인 안 함

## 바뀐 파일

- `interbank-service/src/main/java/com/pocketbank/external/SettlementRecordsLostException.java` (새 파일)
- `interbank-service/src/main/java/com/pocketbank/external/ExternalBankApi.java`
- `interbank-service/src/main/java/com/pocketbank/transfer/SettlementFileTasklet.java`
- `interbank-service/src/main/java/com/pocketbank/transfer/SettlementReconciliationJobConfig.java`
- `interbank-service/src/main/java/com/pocketbank/transfer/SettlementReconciliation.java`
- `interbank-service/src/main/java/com/pocketbank/transfer/InterbankAlerts.java`
- 테스트: `ExternalBankApiTest`, `InterbankAlertsTest`, `SettlementReconciliationTest`
- `ROADMAP.md` (21b 문서 목록·통과 기준), 이 문서

## 남은 작업

- system-test: cron 환경 변수 + DB 직접 입력 + WireMock 정산 파일로 실제 프로세스끼리 대사 확인
- 작업 보관함 `stash@{0}`은 이번에 적용했다. 지우지 않았다
