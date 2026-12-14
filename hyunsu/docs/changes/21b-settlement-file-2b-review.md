# 레슨 21b · 정산 파일 대사 2b — 푸시된 대사 작업 검토 반영

- 상태: 푸시
- 범위: interbank-service 한 모듈 + 2단계 보고서 바로잡기

## 왜

2단계 커밋(`0160117`)에는 이 세션이 쓴 코드 위에 다른 세션의 리뷰 반영(해시 확인·V5·크기 상한·파일 정리)이 함께 들어갔다. 이 세션은 그 변경을 보지 않은 채 푸시했다. 사용자 결정에 따라 그대로 두고 검토했다(비판 에이전트 2개 → 고친 뒤 다시 2개).

## 2단계 보고서 바로잡기

`21b-settlement-file-2-interbank.md`가 커밋과 맞지 않았다. `InterbankAlerts` diff 누락, 파일 목록 오타·V5 누락, 닫히지 않은 코드 블록 9곳, 지금은 틀린 서술이 고친 표시 없이 남음, diff가 커밋 기준이 아님. → 커밋 diff(`git diff 2dcb291 0160117`) 그대로 다시 쓰고, 검토 이력은 글로 남겼다. diff 15개가 커밋과 바이트 단위로 같은 것을 비판 에이전트가 확인했다.

## 운영 코드 (git diff 그대로, 테스트 코드 제외)

### `transfer/SettlementFileTasklet.java`

**왜:** 싣기 단계가 이미 COMPLETED인 날은 파일을 다시 받지 않는다. 비교만 실패한 날이 상대의 410·정정 파일 때문에 막히지 않는다. 판단은 실린 줄 수가 아니라 Batch 실행 기록의 싣기 단계 상태로 한다(끝난 단계는 Batch가 다시 돌리지 않아 파일이 필요 없다). 해시는 `verify`가 낸다.

```diff
diff --git a/hyunsu/interbank-service/src/main/java/com/pocketbank/transfer/SettlementFileTasklet.java b/hyunsu/interbank-service/src/main/java/com/pocketbank/transfer/SettlementFileTasklet.java
index 9db3c67..f6a06c5 100644
--- a/hyunsu/interbank-service/src/main/java/com/pocketbank/transfer/SettlementFileTasklet.java
+++ b/hyunsu/interbank-service/src/main/java/com/pocketbank/transfer/SettlementFileTasklet.java
@@ -6,19 +6,18 @@ import java.io.OutputStream;
 import java.nio.file.Files;
 import java.nio.file.Path;
 import java.nio.file.StandardCopyOption;
-import java.security.DigestOutputStream;
-import java.security.MessageDigest;
-import java.security.NoSuchAlgorithmException;
 import java.time.Clock;
 import java.time.LocalDate;
 import java.time.OffsetDateTime;
 import java.time.temporal.ChronoUnit;
-import java.util.HexFormat;
 import org.slf4j.Logger;
 import org.slf4j.LoggerFactory;
+import org.springframework.batch.core.BatchStatus;
 import org.springframework.batch.core.configuration.annotation.StepScope;
+import org.springframework.batch.core.repository.JobRepository;
 import org.springframework.batch.core.scope.context.ChunkContext;
 import org.springframework.batch.core.step.StepContribution;
+import org.springframework.batch.core.step.StepExecution;
 import org.springframework.batch.core.step.tasklet.Tasklet;
 import org.springframework.batch.infrastructure.repeat.RepeatStatus;
 import org.springframework.beans.factory.annotation.Value;
@@ -34,6 +33,7 @@ class SettlementFileTasklet implements Tasklet {
     private static final Logger log = LoggerFactory.getLogger(SettlementFileTasklet.class);
 
     private final ExternalBankApi externalBankApi;
+    private final JobRepository jobRepository;
     private final SettlementReconciliationProperties properties;
     private final JdbcClient jdbcClient;
     private final TransactionTemplate transactionTemplate;
@@ -43,6 +43,7 @@ class SettlementFileTasklet implements Tasklet {
 
     SettlementFileTasklet(
             ExternalBankApi externalBankApi,
+            JobRepository jobRepository,
             SettlementReconciliationProperties properties,
             JdbcClient jdbcClient,
             TransactionTemplate transactionTemplate,
@@ -50,6 +51,7 @@ class SettlementFileTasklet implements Tasklet {
             Clock clock,
             @Value("#{jobParameters['" + SettlementReconciliationJobConfig.DATE_PARAMETER + "']}") LocalDate date) {
         this.externalBankApi = externalBankApi;
+        this.jobRepository = jobRepository;
         this.properties = properties;
         this.jdbcClient = jdbcClient;
         this.transactionTemplate = transactionTemplate;
@@ -59,25 +61,41 @@ class SettlementFileTasklet implements Tasklet {
     }
 
     @Override
-    public RepeatStatus execute(StepContribution contribution, ChunkContext chunkContext)
-            throws IOException, NoSuchAlgorithmException {
+    public RepeatStatus execute(StepContribution contribution, ChunkContext chunkContext) throws IOException {
+        if (loadCompleted(chunkContext)) {
+            log.info("settlement lines already loaded, not downloading again date={}", date);
+            return RepeatStatus.FINISHED;
+        }
         Path workDir = properties.workDir();
         Files.createDirectories(workDir);
         Path part = SettlementFile.partPath(workDir, date);
-        MessageDigest sha256 = MessageDigest.getInstance("SHA-256");
-        try (OutputStream out = new DigestOutputStream(Files.newOutputStream(part), sha256)) {
+        try (OutputStream out = Files.newOutputStream(part)) {
             externalBankApi.downloadSettlementFile(
                     date, properties.maxFileSize().toBytes(), out);
         }
         SettlementFile.Summary summary = SettlementFile.verify(part, date);
-        requireSameAsFirst(HexFormat.of().formatHex(sha256.digest()), summary);
+        requireSameAsFirst(summary);
         Files.move(part, SettlementFile.path(workDir, date), StandardCopyOption.ATOMIC_MOVE);
         return RepeatStatus.FINISHED;
     }
 
+    // 함정: 싣기 단계가 끝난 날도 다시 받으면, 그 사이 상대가 기록을 잃거나(410) 파일을 고쳤을 때 비교만 남은 그날이 막힌다
+    // 끝난 싣기 단계는 Batch 가 다시 돌리지 않아 파일이 필요 없다. 줄 수로 판단하면 싣기가 끝나기 전에 멈춘 날 파일 없이 이어 읽다 막힌다
+    private boolean loadCompleted(ChunkContext chunkContext) {
+        StepExecution load = jobRepository.getLastStepExecution(
+                chunkContext
+                        .getStepContext()
+                        .getStepExecution()
+                        .getJobExecution()
+                        .getJobInstance(),
+                SettlementReconciliationJobConfig.LOAD_STEP);
+        return load != null && load.getStatus() == BatchStatus.COMPLETED;
+    }
+
     // 정산일마다 처음 검사를 통과한 파일의 해시를 남기고 덮어쓰지 않는다
     // 함정: 싣기는 실행 기록의 줄 위치부터 잇는다. 다시 받은 파일이 다르면 앞 파일의 줄과 섞인다
-    private void requireSameAsFirst(String sha256, SettlementFile.Summary summary) {
+    private void requireSameAsFirst(SettlementFile.Summary summary) {
+        String sha256 = summary.sha256();
         String first = transactionTemplate.execute(tx -> {
             jdbcClient
                     .sql("INSERT INTO settlement_files (settlement_date, sha256, line_count, total, verified_at)"
```

### `transfer/SettlementFile.java`

**왜:** 해시를 원본 바이트가 아니라 검사한 줄 내용(줄마다 `\n`)으로 낸다. 줄바꿈(`\r\n`·`\n`)이나 마지막 줄바꿈 유무만 다른 같은 파일을 "바뀐 파일"로 보지 않는다. 요청 번호는 표준 표기(소문자 UUID)만 받는다. 대·소문자만 다른 같은 번호가 순서 검사를 지나갔다. 예외 메시지 주석이 "줄 내용이 남는다"로 읽히던 것을 고쳤다.

```diff
diff --git a/hyunsu/interbank-service/src/main/java/com/pocketbank/transfer/SettlementFile.java b/hyunsu/interbank-service/src/main/java/com/pocketbank/transfer/SettlementFile.java
index c23df24..c734ae8 100644
--- a/hyunsu/interbank-service/src/main/java/com/pocketbank/transfer/SettlementFile.java
+++ b/hyunsu/interbank-service/src/main/java/com/pocketbank/transfer/SettlementFile.java
@@ -8,8 +8,11 @@ import java.nio.charset.StandardCharsets;
 import java.nio.file.DirectoryStream;
 import java.nio.file.Files;
 import java.nio.file.Path;
+import java.security.MessageDigest;
+import java.security.NoSuchAlgorithmException;
 import java.time.LocalDate;
 import java.time.ZoneId;
+import java.util.HexFormat;
 import java.util.UUID;
 
 // 상대 은행 정산 파일 규격: 머리 "H,정산일" · 완료 송금 "D,요청 번호,원 단위 금액"(요청 번호 문자열 오름차순) · 꼬리 "T,건수,합계"
@@ -45,18 +48,23 @@ final class SettlementFile {
     }
 
     // 함정: 한 줄이라도 틀리면 파일 전체를 거절한다. 일부만 싣고 대사하면 빠진 줄이 전부 "상대에 없음"이 된다
-    // 예외 메시지에는 줄 번호만 둔다. 줄 내용은 작업 실행 기록(exit_message)에 그대로 남는다
+    // 예외 메시지는 작업 실행 기록(exit_message)에 그대로 남아 줄 번호만 넣고 줄 내용은 넣지 않는다
+    // 해시는 읽은 줄 내용으로 낸다. 줄바꿈(\r\n·\n)만 다른 같은 파일을 바뀐 파일로 보지 않는다
     static Summary verify(Path file, LocalDate date) {
+        MessageDigest sha256 = sha256();
         try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
-            if (!("H," + date).equals(reader.readLine())) {
+            String header = reader.readLine();
+            if (!("H," + date).equals(header)) {
                 throw invalid(1, "header");
             }
+            digest(sha256, header);
             String previousRequestId = null;
             long count = 0;
             BigDecimal total = BigDecimal.ZERO;
             int number = 1;
             for (String line = reader.readLine(); line != null; line = reader.readLine()) {
                 number++;
+                digest(sha256, line);
                 String[] fields = line.split(",", -1);
                 if (fields.length == 3 && fields[0].equals("T")) {
                     if (reader.readLine() != null) {
@@ -66,7 +74,7 @@ final class SettlementFile {
                             || parseAmount(fields[2], number).compareTo(total) != 0) {
                         throw invalid(number, "trailer count or total");
                     }
-                    return new Summary(count, total);
+                    return new Summary(count, total, HexFormat.of().formatHex(sha256.digest()));
                 }
                 SettlementLine data = parse(fields, date, number);
                 // 앞 줄과만 비교해 중복과 순서를 함께 본다. 파일이 커도 메모리가 늘지 않는다
@@ -98,7 +106,12 @@ final class SettlementFile {
             if (amount.signum() <= 0) {
                 throw invalid(number, "amount");
             }
-            return new SettlementLine(date, UUID.fromString(fields[1]), amount);
+            UUID requestId = UUID.fromString(fields[1]);
+            // 함정: 대·소문자만 다른 같은 번호가 순서 검사를 지나간다. 표준 표기(소문자)만 받는다
+            if (!requestId.toString().equals(fields[1])) {
+                throw invalid(number, "request id");
+            }
+            return new SettlementLine(date, requestId, amount);
         } catch (IllegalArgumentException e) {
             throw invalid(number, "request id");
         }
@@ -120,8 +133,21 @@ final class SettlementFile {
         }
     }
 
-    // 파일에 실린 완료 송금의 건수·합계(꼬리)
-    record Summary(long count, BigDecimal total) {}
+    // 파일에 실린 완료 송금의 건수·합계(꼬리)와 내용 해시
+    record Summary(long count, BigDecimal total, String sha256) {}
+
+    private static void digest(MessageDigest sha256, String line) {
+        sha256.update(line.getBytes(StandardCharsets.UTF_8));
+        sha256.update((byte) '\n');
+    }
+
+    private static MessageDigest sha256() {
+        try {
+            return MessageDigest.getInstance("SHA-256");
+        } catch (NoSuchAlgorithmException e) {
+            throw new IllegalStateException(e);
+        }
+    }
 
     private static IllegalStateException invalid(int line, String reason) {
         return new IllegalStateException("settlement file invalid line=" + line + " reason=" + reason);
```

### `transfer/SettlementReconciliationJobConfig.java`

**왜:** 싣기 단계 이름을 받기 단계가 찾을 수 있게 상수로 뺐다. 받기 단계가 해시로 섞임을 막는다는 중복 주석을 지웠다.

```diff
diff --git a/hyunsu/interbank-service/src/main/java/com/pocketbank/transfer/SettlementReconciliationJobConfig.java b/hyunsu/interbank-service/src/main/java/com/pocketbank/transfer/SettlementReconciliationJobConfig.java
index f615455..4d75ebf 100644
--- a/hyunsu/interbank-service/src/main/java/com/pocketbank/transfer/SettlementReconciliationJobConfig.java
+++ b/hyunsu/interbank-service/src/main/java/com/pocketbank/transfer/SettlementReconciliationJobConfig.java
@@ -35,6 +35,7 @@ class SettlementReconciliationJobConfig {
 
     static final String JOB_NAME = "settlementReconciliation";
     static final String DATE_PARAMETER = "settlementDate";
+    static final String LOAD_STEP = "loadSettlementLines";
     private static final int CHUNK_SIZE = 500;
 
     private static final Logger log = LoggerFactory.getLogger(SettlementReconciliationJobConfig.class);
@@ -80,7 +81,6 @@ class SettlementReconciliationJobConfig {
     }
 
     // 청크마다 커밋하고 읽은 줄 수를 실행 기록에 남긴다. 중간에 실패하면 다음 실행이 그 줄부터 잇는다
-    // 다시 받은 파일이 처음과 같은지는 받기 단계가 해시로 확인한다. 다르면 앞 파일 줄과 섞인다
     @Bean
     Step loadSettlementLines(
             JobRepository jobRepository,
@@ -88,7 +88,7 @@ class SettlementReconciliationJobConfig {
             FlatFileItemReader<String> settlementFileReader,
             ItemProcessor<String, SettlementLine> settlementLineProcessor,
             JdbcBatchItemWriter<SettlementLine> settlementLineWriter) {
-        return new StepBuilder("loadSettlementLines", jobRepository)
+        return new StepBuilder(LOAD_STEP, jobRepository)
                 .<String, SettlementLine>chunk(CHUNK_SIZE)
                 .transactionManager(transactionManager)
                 .reader(settlementFileReader)
```

### `transfer/SettlementReconciliation.java`

**왜:** 지금 코드에 없는 옛 방식(실행 컨텍스트)과 비교하는 이력 주석을 지웠다.

```diff
diff --git a/hyunsu/interbank-service/src/main/java/com/pocketbank/transfer/SettlementReconciliation.java b/hyunsu/interbank-service/src/main/java/com/pocketbank/transfer/SettlementReconciliation.java
index c4307c1..a61e106 100644
--- a/hyunsu/interbank-service/src/main/java/com/pocketbank/transfer/SettlementReconciliation.java
+++ b/hyunsu/interbank-service/src/main/java/com/pocketbank/transfer/SettlementReconciliation.java
@@ -75,7 +75,6 @@ class SettlementReconciliation {
                 alerts.reportSettlementFailed();
                 return execution.getStatus();
             }
-            // 실행 컨텍스트가 아니라 표에서 센다. 비교 단계가 끝난 뒤 컨텍스트 저장 전에 멈추면 건수가 없다
             int mismatches = jdbcClient
                     .sql("SELECT count(*) FROM settlement_mismatches WHERE settlement_date = ?")
                     .param(date)
```

### `transfer/SettlementReconciliationProperties.java`

**왜:** 작업 끝 정리 설명이 작업 구성과 겹쳐 지웠다.

```diff
diff --git a/hyunsu/interbank-service/src/main/java/com/pocketbank/transfer/SettlementReconciliationProperties.java b/hyunsu/interbank-service/src/main/java/com/pocketbank/transfer/SettlementReconciliationProperties.java
index 6ff7e29..027a23a 100644
--- a/hyunsu/interbank-service/src/main/java/com/pocketbank/transfer/SettlementReconciliationProperties.java
+++ b/hyunsu/interbank-service/src/main/java/com/pocketbank/transfer/SettlementReconciliationProperties.java
@@ -7,7 +7,7 @@ import org.springframework.boot.context.properties.ConfigurationProperties;
 import org.springframework.util.unit.DataSize;
 import org.springframework.validation.annotation.Validated;
 
-// workDir: 내려받은 정산 파일을 작업 하나 동안 두는 곳. 이 작업만 쓴다(작업이 끝나면 settlement-* 를 지운다)
+// workDir: 내려받은 정산 파일을 작업 하나 동안 두는 곳. 이 작업만 쓴다
 // lookbackDays: 어제부터 이만큼 거슬러 끝나지 않은 정산일을 다시 돌린다. 상대 은행이나 이 서비스가 하루 넘게 멈춰도 놓치지 않는다
 // maxFileSize: 이보다 큰 응답은 받다가 끊는다. 상한이 없으면 잘못된 응답이 디스크를 채운다
 @Validated
```

## 테스트

| 테스트 | 확인하는 것 | 종류 |
|---|---|---|
| `SettlementReconciliationTest` 다_실은_뒤_비교만_실패한_날은_다시_받지_않아_상대가_기록을_잃어도_끝낸다 (새로) | 다른 트랜잭션이 불일치 행을 쥐어 비교 단계만 실패 → 상대가 410 → 다음 실행이 다시 받지 않고 끝냄 | 재현(고치기 전 실패) |
| 〃 줄바꿈만_다른_같은_파일을_다시_받으면_이어서_끝낸다 (새로) | 두 번째 청크에서 실패 → 같은 내용 CRLF 파일 → 바뀐 파일로 보지 않고 601줄 완료 | 재현 |
| 〃 꼬리가_맞지_않거나_줄이_깨진_파일은… (대문자 UUID 추가) | 표준 표기가 아닌 요청 번호 거절 | 재현 |
| 〃 처음_받은_파일이_깨졌으면_고친_파일로_끝낸다 (새로) | 검사에 실패한 파일의 해시는 남지 않아 고친 파일로 끝냄 | 회귀 방지(고치기 전에도 통과) |
| `SettlementFileSizeLimitTest` (새로) | 작업이 설정한 크기 상한(100B)으로 받아 실패·알림, 한 줄도 싣지 않음 | 회귀 방지. 상한을 지우는 돌연변이가 살아남던 공백 |

## 검증

- 재현: 위 "재현" 3개가 고치기 전 실패 → 고친 뒤 통과
- 돌연변이 5개 모두 잡힘: 다시 받기 건너뛰기 제거, 싣기 단계가 실패해도 건너뛰기, 표준 표기 검사 제거, 해시에 줄 내용 밖의 값 섞기, 크기 상한 무시
- `./gradlew check`: 종료 코드 0

## 검토 결과

1차(푸시된 코드):

- **MUST FIX**: 코드에는 없음. 2단계 보고서가 커밋과 맞지 않음 → 바로잡음
- **KEEP(확인)**: 비교 SQL의 `ON CONFLICT`는 필요하다. Batch 6.0.6에서 tasklet 실행·단계 컨텍스트 저장은 한 트랜잭션이고 단계 COMPLETED 기록은 그 밖이라, 그 사이에 멈추면 비교가 다시 돈다. 2단계 처음 구현에서 "가상 방어"라며 뺀 판단이 틀렸다(다른 세션이 복원)
- **SHOULD IMPROVE (고침)**: 다 실은 날도 다시 받아 410·정정 파일에 막힘, CRLF만 달라도 바뀐 파일, 대·소문자 UUID, 테스트 공백, 이력·오해·중복 주석

2차(고친 코드):

- **MUST FIX (고침)**: 처음엔 "실린 줄 수 = 처음 파일 건수"면 다시 받지 않게 했다. 그러면 줄은 다 실렸는데 싣기 단계가 COMPLETED로 기록되기 전에 멈춘 날, 다음 실행이 파일 없이 싣기 단계를 저장된 위치부터 다시 열다 실패해 그날이 영영 막힌다(FlatFileItemReader 재시작 위치 이동). → 판단을 Batch 실행 기록의 싣기 단계 상태로 바꾸고, 이를 위해 넣었던 `strict(false)`와 비교 전 건수 대조를 지웠다(어느 테스트도 지나지 않던 코드)
- **MUST FIX (고침)**: "건수·합계는 비교 단계가 쓴다"는 주석이 사실이 아니었다 → 지움
- **DEFER**: 해시 방식이 바뀌어, 배포 시점에 옛 방식(원본 바이트) 해시가 남아 있고 덜 실린 날이 있으면 그날은 "파일 바뀜"으로 멈춘다. 학습 환경의 DB에 그런 행이 있는지는 확인 안 함. 있으면 소유자 계정으로 그 정산일 행을 지우고 다시 돌린다
- **DEFER**: `settlement_files.total`은 넣기만 하고 읽지 않는다(감사용 기록으로 둔다). 처음 파일이 해시만 남기고 싣기 전에 실패한 날에 상대가 정정 파일을 내면 사람이 풀어야 한다
- **ALTERNATIVE**: 실제 은행이 요청 번호를 대문자로 돌려주면 그날 파일 전체가 거절된다. 은행 규격에 맞춰 정한다

## 바뀐 파일

- `interbank-service/src/main/java/com/pocketbank/transfer/SettlementFile.java`
- `interbank-service/src/main/java/com/pocketbank/transfer/SettlementFileTasklet.java`
- `interbank-service/src/main/java/com/pocketbank/transfer/SettlementReconciliation.java`
- `interbank-service/src/main/java/com/pocketbank/transfer/SettlementReconciliationJobConfig.java`
- `interbank-service/src/main/java/com/pocketbank/transfer/SettlementReconciliationProperties.java`
- `interbank-service/src/test/java/com/pocketbank/transfer/SettlementReconciliationTest.java`
- `interbank-service/src/test/java/com/pocketbank/transfer/SettlementFileSizeLimitTest.java` (새로)
- `docs/changes/21b-settlement-file-2-interbank.md` (커밋 기준으로 다시 씀)
- `docs/changes/21b-settlement-file-2b-review.md` (새로)

## 남은 작업

- 4단계(작업 보관함 `stash@{0}`에 시작분): 410 `RECORDS_LOST`를 "대사 불가"로 한 번 기록·알리고 다시 받지 않기
- system-test: cron 환경 변수 + DB 직접 입력 + WireMock 정산 파일로 실제 프로세스끼리 대사 확인
