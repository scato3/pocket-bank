# 레슨 20·21 · 거래 이벤트 발행과 알림 서비스 (커밋 뒤 Kafka 발행 · 소비자 멱등 · DLT · 원장 기반 누락 대사)

- 상태: 푸시

## 사용자 결정

- 거래 이벤트를 받아 후속 처리하는 쪽: 새 알림 서비스(notification-service)
- 발행 방식: **별도 아웃박스 테이블을 두지 않는다.** 거래 커밋 뒤 Kafka로 발행하고, 소비자 멱등·DLT, 원장 기반 누락 대사를 만든다
  - 전표 번호 발급 순서와 커밋 순서가 다를 수 있어 대사 커서로 거래가 영구 누락되지 않게 한다
  - Kafka 발행 실패가 이미 커밋된 금융 거래의 결과에 영향을 주지 않게 한다
  - 불필요한 추상화나 이벤트 관리 프레임워크를 들이지 않는다
- 검토한 대안(이 순서로 제안했고 사용자가 2번을 골랐다): ① 원장을 아웃박스로(커서 발행기만) ② 커밋 뒤 발행 + 분 단위 대사 ③ 아웃박스 테이블. 사용자 판단 근거: 아웃박스는 이벤트 테이블·발행 상태·생애주기·인덱스를 모두 관리해야 하고, 소비 실패는 DLT 운영으로, 유실은 대사로 맞출 수 있다

## 흐름

```
[계정계] 거래 트랜잭션 ─ 전표 save ─ @DomainEvents ─┐
                                                   │ AFTER_COMMIT (롤백이면 안 옴)
                       전용 스레드 2개 ◀─ 큐(1만, 차면 버림) ◀┘
                          │ 커밋된 원장을 다시 읽어 메시지 생성
                          ▼
               Kafka pocketbank.account.transaction-posted (키 = 거래 번호)
                          │
[알림 서비스] @KafkaListener ─ 받은 기록(PK 거래 번호) ON CONFLICT DO NOTHING ─ 처음이면 계좌별 알림
                          │ 실패: 독 메시지(읽기 실패·DB 앞 검사 실패)만 바로 DLT(.dlt) / 나머지는 처리될 때까지 재시도(15초 넘으면 알림)
[계정계] 매 분 누락 대사: (커서, min(지금 − lag, 커서 + 2분)] 구간 전표 → 알림 서비스에 "받았나" → 빠진 것만 재발행 → 커서 이동
```

## 재현 (실패 → 통과)

| 재현 | 고치기 전 | 고친 뒤 |
|---|---|---|
| 입금·이체가 커밋되면 이벤트가 나간다 | 메시지 없음(2건 실패) | 통과 |
| 같은 이벤트를 두 번 받으면 알림이 두 번(ROADMAP 21) | 받은 기록 확인을 빼면 알림 4개 / `ON CONFLICT`를 빼면 두 번째가 중복이 아니라 실패(DLT)로 처리 | 한 번만, 두 번째는 "중복"으로 처리 |
| 늦게 커밋된 전표를 대사가 건너뛴다(커서 함정) | lag 없이 "지금"까지 닫으면 실패 | 통과 |
| DB가 커넥션을 못 줄 때(`CannotCreateTransactionException`) 무한 재시도인가(외부 리뷰) | 기본 재시도 뒤 DLT(단위 테스트 실패) | 분류를 뒤집어 해결 |
| 알림 테이블이 오래 잠기면(잠금 대기 초과 `55P03`) | 15초 뒤 DLT로 감(통합 테스트 실패) | DLT 없이 기다렸다가 처리, 알림 한 번 |
| `"direction":null` 메시지 | NPE로 끝없이 재시도해 파티션 정지(검사 테스트 실패) | 바로 DLT |
| 금액 `1E+2147483647` | 자릿수 계산이 넘쳐 검사 통과 → DB에서 끝없이 재시도 | 바로 DLT |

## 운영 코드·설정 (git diff 그대로, 테스트 코드 제외)

### `account-service/build.gradle.kts`

```diff
diff --git a/hyunsu/account-service/build.gradle.kts b/hyunsu/account-service/build.gradle.kts
index 4f4026b..44b70f6 100644
--- a/hyunsu/account-service/build.gradle.kts
+++ b/hyunsu/account-service/build.gradle.kts
@@ -9,6 +9,8 @@ val querydslVersion = "7.7"
 dependencies {
     implementation("org.springframework.boot:spring-boot-starter-data-jpa")
     implementation("org.springframework.boot:spring-boot-starter-flyway")
+    // 거래 이벤트(알림)를 Kafka 로 보낸다
+    implementation("org.springframework.boot:spring-boot-starter-kafka")
     implementation("org.flywaydb:flyway-database-postgresql")
     developmentOnly("org.springframework.boot:spring-boot-docker-compose")
     runtimeOnly("org.postgresql:postgresql")
@@ -21,6 +23,9 @@ dependencies {
     testImplementation("org.springframework.boot:spring-boot-starter-flyway-test")
     testImplementation("org.springframework.boot:spring-boot-testcontainers")
     testImplementation("org.testcontainers:testcontainers-postgresql")
+    testImplementation("org.testcontainers:testcontainers-kafka")
+    // 알림 서비스 HTTP(받은 거래 조회)를 흉내 낸다
+    testImplementation("org.wiremock:wiremock-standalone:3.13.1")
 }
 
 // 테스트는 모듈 폴더에서 돈다. 저장소 루트에서 돌면 개발자의 .env 를 설정으로 읽는다
```

**왜:** Kafka 발행(`spring-boot-starter-kafka`, 버전은 Boot BOM: spring-kafka 4.1.2, kafka-clients 4.2.2). 테스트용 Kafka 컨테이너와 알림 서비스 HTTP 흉내(WireMock).

### `account-service/src/main/resources/application.yml`

```diff
diff --git a/hyunsu/account-service/src/main/resources/application.yml b/hyunsu/account-service/src/main/resources/application.yml
index 5af8427..1c49493 100644
--- a/hyunsu/account-service/src/main/resources/application.yml
+++ b/hyunsu/account-service/src/main/resources/application.yml
@@ -29,6 +29,9 @@ spring:
   flyway:
     user: ${POSTGRES_USER}
     password: ${POSTGRES_PASSWORD}
+    # 함정: Flyway 가 잠금을 트랜잭션으로 쥐면 CREATE INDEX CONCURRENTLY(V31)가 그 트랜잭션이 끝나길 기다려 영영 멈춘다
+    postgresql:
+      transactional-lock: false
 
   jpa:
     open-in-view: false
@@ -41,11 +44,22 @@ spring:
         connection:
           provider_disables_autocommit: true
 
-  # 예약 작업 스레드. 영업일 전환·마감·대사가 서로를 기다리지 않게 둔다
+  # 예약 작업 스레드. 영업일 전환·마감·대사·거래 이벤트 대사가 서로를 기다리지 않게 둔다
   task:
     scheduling:
       pool:
-        size: 2
+        size: 3
+
+  # 거래 이벤트(알림) 발행. 발행은 커밋 뒤 별도 스레드라 여기 상한이 거래 응답을 늦추지 않는다
+  kafka:
+    bootstrap-servers: ${KAFKA_BOOTSTRAP_SERVERS:localhost:9092}
+    producer:
+      acks: all
+      properties:
+        # 브로커가 없을 때 send() 가 메타데이터를 기다리는 상한. 기본 60초면 발행 스레드가 오래 묶인다
+        max.block.ms: 5000
+        request.timeout.ms: 5000
+        delivery.timeout.ms: 15000
 
   # bootRun 이 docker compose 와 같은 .env 를 읽는다. 없으면 환경변수만 본다
   config:
@@ -80,3 +94,16 @@ pocketbank:
     # 영업일 전환 주기(한국 시간). 자정 실행을 놓치거나 실패해도 10분 안에 따라잡는다
     # 이미 넘어갔으면 잠그지 않고 끝난다. 앱 시작 때도 한 번 돈다
     switch-cron: "0 */10 * * * *"
+  transaction-events:
+    topic: pocketbank.account.transaction-posted
+    reconciliation:
+      # 커밋 뒤 발행에서 빠진 거래를 알림 서비스의 받은 기록과 대조해 다시 보낸다(한국 시간). "-" 면 끈다
+      cron: "30 * * * * *"
+      # 함정: 트랜잭션이 커밋될 수 있는 시간보다 길어야 한다(TransactionEventReconciliationJob)
+      lag: 1m
+      # 한 번에 보는 구간. 주기(1분)보다 길어 밀린 구간을 따라잡고, 잠금(5분) 안에 끝날 만큼 짧다
+      max-window: 2m
+    notification-service:
+      base-url: ${POCKETBANK_NOTIFICATION_SERVICE_URL:http://localhost:8083}
+      connect-timeout: 1s
+      read-timeout: 5s
```

**왜:** - 예약 작업 스레드 2 → 3: 작업이 셋(대사·영업일 전환·거래 이벤트 대사)이라 둘이면 1분마다 도는 이벤트 대사가 영업일 전환을 밀어낸다(비판 리뷰)
- Kafka 생산자: `acks=all`, `max.block.ms` 5초(기본 60초면 브로커가 없을 때 발행 스레드가 오래 묶인다). 발행은 커밋 뒤 별도 스레드라 이 값이 거래 응답을 늦추지 않는다
- 누락 대사: 1분마다, lag 1분, 한 번에 2분 구간. 2분은 주기(1분)보다 길어 밀린 구간을 따라잡는다(처음 10분 → 리뷰에서 줄임). 구간에 거래가 아주 많고 브로커가 느리면 잠금(5분)을 넘길 수 있다(중복 재발행은 소비자가 흡수)
- Flyway `postgresql.transactional-lock: false`: Flyway가 잠금을 트랜잭션으로 쥐면 `CREATE INDEX CONCURRENTLY`(V31)가 그 트랜잭션이 끝나길 기다려 영영 멈춘다(테스트가 10분 넘게 멈춰 발견)

### `account-service/src/main/resources/db/migration/V30__transaction_event_reconciliation.sql` (새)

```diff
diff --git a/account-service/src/main/resources/db/migration/V30__transaction_event_reconciliation.sql b/account-service/src/main/resources/db/migration/V30__transaction_event_reconciliation.sql
new file mode 100644
index 0000000..553c352
--- /dev/null
+++ b/account-service/src/main/resources/db/migration/V30__transaction_event_reconciliation.sql
@@ -0,0 +1,13 @@
+-- 거래 이벤트 누락 대사가 어디까지 확인했는지(전표 posted_at). 한 행만 둔다
+CREATE TABLE transaction_event_reconciliation (
+    id            SMALLINT    NOT NULL DEFAULT 1,
+    checked_until TIMESTAMPTZ NOT NULL,
+    CONSTRAINT pk_transaction_event_reconciliation PRIMARY KEY (id),
+    CONSTRAINT ck_transaction_event_reconciliation_single CHECK (id = 1)
+);
+
+-- 이 마이그레이션 뒤의 거래부터 본다. 그 전 거래는 이벤트를 보낸 적이 없다
+INSERT INTO transaction_event_reconciliation (id, checked_until) VALUES (1, now());
+
+GRANT SELECT ON transaction_event_reconciliation TO pocketbank_app;
+GRANT UPDATE (checked_until) ON transaction_event_reconciliation TO pocketbank_app;
```

**왜:** - 누락 대사 커서 한 행. 초기값 `now()`: 이 마이그레이션 전 거래는 이벤트를 보낸 적이 없다(롤링 배포 중 옛 인스턴스가 쓴 전표는 대사가 보낸다)
- 인덱스는 V31로 뗐다(아래)

### `account-service/src/main/resources/db/migration/V31__index_journal_entries_posted_at.sql` (새)

```diff
diff --git a/account-service/src/main/resources/db/migration/V31__index_journal_entries_posted_at.sql b/account-service/src/main/resources/db/migration/V31__index_journal_entries_posted_at.sql
new file mode 100644
index 0000000..e5322d9
--- /dev/null
+++ b/account-service/src/main/resources/db/migration/V31__index_journal_entries_posted_at.sql
@@ -0,0 +1,4 @@
+-- 거래 이벤트 누락 대사가 posted_at 구간으로 전표를 고른다
+-- 함정: CONCURRENTLY 없이 만들면 다 만들 때까지 전표 INSERT(모든 입출금)가 막힌다. CONCURRENTLY 는 트랜잭션 안에서 못 돌아
+-- 이 파일만 트랜잭션 밖에서 돈다(V31__…sql.conf). 실패하면 INVALID 인덱스가 남아 지우고 다시 돌려야 한다
+CREATE INDEX CONCURRENTLY ix_journal_entries_posted_at ON journal_entries (posted_at);
```

**왜:** - 대사가 `posted_at` 구간으로 고른다. `CONCURRENTLY`: 없이 만들면 다 만들 때까지 전표 INSERT(모든 입출금)가 막힌다. 아직 적용 전이라 지금 고쳤다(적용 뒤에는 체크섬 때문에 못 고친다, 검증 리뷰)

### `account-service/src/main/resources/db/migration/V31__index_journal_entries_posted_at.sql.conf` (새)

```diff
diff --git a/account-service/src/main/resources/db/migration/V31__index_journal_entries_posted_at.sql.conf b/account-service/src/main/resources/db/migration/V31__index_journal_entries_posted_at.sql.conf
new file mode 100644
index 0000000..73bd53a
--- /dev/null
+++ b/account-service/src/main/resources/db/migration/V31__index_journal_entries_posted_at.sql.conf
@@ -0,0 +1 @@
+executeInTransaction=false
```

**왜:** `CONCURRENTLY`는 트랜잭션 안에서 못 돌아 이 마이그레이션만 트랜잭션 밖에서 돈다.

### `account-service/src/main/java/com/pocketbank/account/domain/JournalEntryEntity.java`

```diff
diff --git a/hyunsu/account-service/src/main/java/com/pocketbank/account/domain/JournalEntryEntity.java b/hyunsu/account-service/src/main/java/com/pocketbank/account/domain/JournalEntryEntity.java
index 82b8b98..6d24788 100644
--- a/hyunsu/account-service/src/main/java/com/pocketbank/account/domain/JournalEntryEntity.java
+++ b/hyunsu/account-service/src/main/java/com/pocketbank/account/domain/JournalEntryEntity.java
@@ -22,6 +22,7 @@ import java.time.temporal.ChronoUnit;
 import java.util.ArrayList;
 import java.util.List;
 import java.util.UUID;
+import org.springframework.data.domain.DomainEvents;
 
 // 원장 전표. 추가만 한다. 만든 뒤 바꾸는 건 취소 표시(status)뿐이고, 취소는 차대를 뒤집은 새 전표(역분개)로 남긴다
 @Entity
@@ -64,6 +65,13 @@ class JournalEntryEntity {
 
     protected JournalEntryEntity() {}
 
+    // 저장(save)할 때 Spring Data 가 낸다(TransactionEventPublisher 가 받는다)
+    // 함정: 전표는 한 번만 save 한다. 원전표의 취소 표시는 변경 감지로 저장돼 이벤트가 다시 나가지 않는다
+    @DomainEvents
+    List<TransactionPosted> postedEvents() {
+        return List.of(new TransactionPosted(publicId));
+    }
+
     // 고객이 맡긴 돈은 은행이 돌려줘야 할 부채라 대변 고객예금, 들어온 현금은 자산이라 차변
     static JournalEntryEntity deposit(long accountId, BigDecimal amount, Instant postedAt, LocalDate accountingDate) {
         return create(
```

**왜:** 전표를 `save`할 때 Spring Data `@DomainEvents`로 앱 내부 이벤트를 낸다. 전표를 저장하는 곳이 다섯 군데(입금·출금·이체·취소·타행 확정)라 한 곳(엔티티)에서 낸다. 원전표의 취소 표시는 변경 감지로 저장돼 이벤트가 다시 나가지 않는다(역분개 전표가 따로 나간다)

### `account-service/src/main/java/com/pocketbank/account/domain/JournalEntryRepository.java`

```diff
diff --git a/hyunsu/account-service/src/main/java/com/pocketbank/account/domain/JournalEntryRepository.java b/hyunsu/account-service/src/main/java/com/pocketbank/account/domain/JournalEntryRepository.java
index ce7ac64..e87d416 100644
--- a/hyunsu/account-service/src/main/java/com/pocketbank/account/domain/JournalEntryRepository.java
+++ b/hyunsu/account-service/src/main/java/com/pocketbank/account/domain/JournalEntryRepository.java
@@ -1,6 +1,8 @@
 package com.pocketbank.account.domain;
 
 import jakarta.persistence.LockModeType;
+import java.time.Instant;
+import java.util.List;
 import java.util.Optional;
 import java.util.UUID;
 import org.springframework.data.jpa.repository.Lock;
@@ -17,4 +19,9 @@ interface JournalEntryRepository extends Repository<JournalEntryEntity, Long> {
     // 앱 계정은 status 컬럼 UPDATE 권한만 있어도 FOR UPDATE 잠금이 된다
     @Lock(LockModeType.PESSIMISTIC_WRITE)
     Optional<JournalEntryEntity> findForUpdateByPublicId(UUID publicId);
+
+    // 거래 이벤트 누락 대사가 구간의 거래 번호만 읽는다(ix_journal_entries_posted_at)
+    List<PublicId> findByPostedAtGreaterThanAndPostedAtLessThanEqual(Instant fromExclusive, Instant toInclusive);
+
+    record PublicId(UUID publicId) {}
 }
```

**왜:** 누락 대사의 구간 조회. 단순 조회라 쿼리 메서드 + 거래 번호만 읽는 레코드 프로젝션(프로젝트 조회 규칙).

### `account-service/src/main/java/com/pocketbank/account/domain/AccountAlerts.java`

```diff
diff --git a/hyunsu/account-service/src/main/java/com/pocketbank/account/domain/AccountAlerts.java b/hyunsu/account-service/src/main/java/com/pocketbank/account/domain/AccountAlerts.java
index e67fd40..194f17b 100644
--- a/hyunsu/account-service/src/main/java/com/pocketbank/account/domain/AccountAlerts.java
+++ b/hyunsu/account-service/src/main/java/com/pocketbank/account/domain/AccountAlerts.java
@@ -58,4 +58,13 @@ class AccountAlerts {
                 "holidays-missing",
                 Map.of("holidayYear", String.valueOf(year)));
     }
+
+    // 알림 서비스가 받지 못한 거래를 다시 보냈다. 원인은 발행 실패(브로커 장애·앱 종료)이거나 알림 소비 지연이다
+    void reportTransactionEventsRepublished(int count) {
+        errorReporter.reportAlert(
+                "transaction events republished",
+                SentryLevel.WARNING,
+                "transaction-events-republished",
+                Map.of("republishedCount", String.valueOf(count)));
+    }
 }
```

**왜:** 대사가 다시 보낸 건수를 WARNING으로. 원인은 발행 실패이거나 알림 소비 지연이다(처음 문구가 원인을 발행으로만 가리켜 리뷰에서 고침).

### `account-service/src/main/java/com/pocketbank/account/domain/TransactionPosted.java` (새)

```diff
diff --git a/account-service/src/main/java/com/pocketbank/account/domain/TransactionPosted.java b/account-service/src/main/java/com/pocketbank/account/domain/TransactionPosted.java
new file mode 100644
index 0000000..8672218
--- /dev/null
+++ b/account-service/src/main/java/com/pocketbank/account/domain/TransactionPosted.java
@@ -0,0 +1,6 @@
+package com.pocketbank.account.domain;
+
+import java.util.UUID;
+
+// 원장에 거래(전표) 하나가 들어갔다. 트랜잭션 안에서 나는 앱 내부 이벤트다
+record TransactionPosted(UUID transactionId) {}
```

**왜:** 원장에 거래 하나가 들어갔다는 앱 내부 이벤트(트랜잭션 안).

### `account-service/src/main/java/com/pocketbank/account/domain/TransactionMessage.java` (새)

```diff
diff --git a/account-service/src/main/java/com/pocketbank/account/domain/TransactionMessage.java b/account-service/src/main/java/com/pocketbank/account/domain/TransactionMessage.java
new file mode 100644
index 0000000..c88b91f
--- /dev/null
+++ b/account-service/src/main/java/com/pocketbank/account/domain/TransactionMessage.java
@@ -0,0 +1,20 @@
+package com.pocketbank.account.domain;
+
+import java.math.BigDecimal;
+import java.time.Instant;
+import java.time.LocalDate;
+import java.util.List;
+import java.util.UUID;
+
+// 밖(알림 서비스)으로 보내는 거래 이벤트. 고객 계좌별 돈의 움직임을 싣는다
+// 함정: 필드를 바꾸면 받는 쪽이 읽지 못한다. 더하는 것만 하고, 빼거나 이름을 바꾸려면 새 토픽을 쓴다
+record TransactionMessage(
+        UUID transactionId, String type, Instant postedAt, LocalDate accountingDate, List<Movement> movements) {
+
+    record Movement(String accountNumber, Direction direction, BigDecimal amount) {}
+
+    enum Direction {
+        IN,
+        OUT
+    }
+}
```

**왜:** 밖으로 보내는 메시지. 고객 계좌별 움직임(계좌번호·IN/OUT·금액). 받는 쪽은 자기 타입을 따로 둔다(서비스끼리 타입 공유 안 함).

### `account-service/src/main/java/com/pocketbank/account/domain/TransactionMessages.java` (새)

```diff
diff --git a/account-service/src/main/java/com/pocketbank/account/domain/TransactionMessages.java b/account-service/src/main/java/com/pocketbank/account/domain/TransactionMessages.java
new file mode 100644
index 0000000..409d617
--- /dev/null
+++ b/account-service/src/main/java/com/pocketbank/account/domain/TransactionMessages.java
@@ -0,0 +1,104 @@
+package com.pocketbank.account.domain;
+
+import static java.util.stream.Collectors.groupingBy;
+import static java.util.stream.Collectors.toList;
+
+import com.pocketbank.account.domain.JournalLineEntity.LedgerAccount;
+import com.pocketbank.account.domain.JournalLineEntity.Side;
+import com.pocketbank.account.domain.TransactionMessage.Direction;
+import com.pocketbank.account.domain.TransactionMessage.Movement;
+import com.querydsl.core.Tuple;
+import com.querydsl.jpa.impl.JPAQueryFactory;
+import jakarta.persistence.EntityManager;
+import java.time.Instant;
+import java.util.ArrayList;
+import java.util.LinkedHashMap;
+import java.util.List;
+import java.util.UUID;
+import org.springframework.stereotype.Component;
+import org.springframework.transaction.annotation.Transactional;
+
+// 원장(커밋된 전표)에서 거래 이벤트를 만든다. 커밋 뒤 발행과 누락 대사가 같은 내용을 보내도록 한 곳에서 만든다
+@Component
+class TransactionMessages {
+
+    // 함정: IN 목록은 바인드 변수라 PostgreSQL 상한(65,535개)이 있다. 밀린 구간을 다시 보낼 때 넘지 않게 나눠 읽는다
+    static final int CHUNK = 500;
+
+    private static final QJournalEntryEntity entry = QJournalEntryEntity.journalEntryEntity;
+    private static final QJournalLineEntity line = QJournalLineEntity.journalLineEntity;
+    private static final QAccountEntity account = QAccountEntity.accountEntity;
+
+    private final JPAQueryFactory queryFactory;
+    private final JournalEntryRepository journalEntryRepository;
+
+    TransactionMessages(EntityManager entityManager, JournalEntryRepository journalEntryRepository) {
+        this.queryFactory = new JPAQueryFactory(entityManager);
+        this.journalEntryRepository = journalEntryRepository;
+    }
+
+    // 고객 계좌가 없는 전표도 움직임 없이 돌려준다. 받는 쪽이 받았다고 기록해야 누락 대사가 다시 보내지 않는다
+    @Transactional(readOnly = true)
+    List<TransactionMessage> find(List<UUID> transactionIds) {
+        List<TransactionMessage> messages = new ArrayList<>();
+        for (int from = 0; from < transactionIds.size(); from += CHUNK) {
+            messages.addAll(findChunk(transactionIds.subList(from, Math.min(from + CHUNK, transactionIds.size()))));
+        }
+        return messages;
+    }
+
+    // posted_at 이 (from, to] 인 전표. 누락 대사가 구간마다 한 번씩 확인한다
+    @Transactional(readOnly = true)
+    List<UUID> postedBetween(Instant fromExclusive, Instant toInclusive) {
+        return journalEntryRepository
+                .findByPostedAtGreaterThanAndPostedAtLessThanEqual(fromExclusive, toInclusive)
+                .stream()
+                .map(JournalEntryRepository.PublicId::publicId)
+                .toList();
+    }
+
+    private List<TransactionMessage> findChunk(List<UUID> transactionIds) {
+        List<Tuple> rows = queryFactory
+                .select(
+                        entry.publicId,
+                        entry.entryType,
+                        entry.postedAt,
+                        entry.accountingDate,
+                        account.accountNumber,
+                        line.side,
+                        line.amount)
+                .from(entry)
+                .leftJoin(line)
+                .on(line.journalEntry.eq(entry), line.ledgerAccount.eq(LedgerAccount.CUSTOMER_DEPOSIT))
+                // 줄은 계좌를 id 로만 가리켜 ON 조건으로 잇는다
+                .leftJoin(account)
+                .on(account.id.eq(line.accountId))
+                .where(entry.publicId.in(transactionIds))
+                .orderBy(entry.id.asc(), line.id.asc())
+                .fetch();
+        return rows.stream()
+                .collect(groupingBy(row -> row.get(entry.publicId), LinkedHashMap::new, toList()))
+                .values()
+                .stream()
+                .map(TransactionMessages::toMessage)
+                .toList();
+    }
+
+    // 함정: 고객예금은 부채라 대변(CREDIT)이 들어온 돈, 차변(DEBIT)이 나간 돈이다
+    private static TransactionMessage toMessage(List<Tuple> rows) {
+        Tuple first = rows.getFirst();
+        List<Movement> movements = rows.stream()
+                .filter(row -> row.get(account.accountNumber) != null)
+                .map(row -> new Movement(
+                        row.get(account.accountNumber),
+                        row.get(line.side) == Side.CREDIT ? Direction.IN : Direction.OUT,
+                        row.get(line.amount)))
+                .toList();
+        return new TransactionMessage(
+                first.get(entry.publicId),
+                first.get(entry.entryType).name(),
+                first.get(entry.postedAt),
+                first.get(entry.accountingDate),
+                movements);
+    }
+}
```

**왜:** - 커밋된 원장에서 메시지를 만든다. 커밋 뒤 발행과 누락 대사가 같은 내용을 보내도록 한 곳에서 만든다
- 처음에는 JdbcClient SQL이었다 → 리뷰 MUST FIX: 조인 조회는 QueryDSL(프로젝트 규칙, 전표·줄·계좌 모두 엔티티가 있다)
- 500개씩 나눠 읽는다: 밀린 구간을 다시 보낼 때 `IN` 바인드 변수가 PostgreSQL 상한(65,535)을 넘으면 매번 같은 구간에서 실패해 커서가 영영 멈춘다(리뷰)

### `account-service/src/main/java/com/pocketbank/account/domain/TransactionEventProperties.java` (새)

```diff
diff --git a/account-service/src/main/java/com/pocketbank/account/domain/TransactionEventProperties.java b/account-service/src/main/java/com/pocketbank/account/domain/TransactionEventProperties.java
new file mode 100644
index 0000000..636fa44
--- /dev/null
+++ b/account-service/src/main/java/com/pocketbank/account/domain/TransactionEventProperties.java
@@ -0,0 +1,14 @@
+package com.pocketbank.account.domain;
+
+import java.time.Duration;
+import org.springframework.boot.context.properties.ConfigurationProperties;
+
+// 거래 이벤트(알림) 발행과 누락 대사 설정
+@ConfigurationProperties(prefix = "pocketbank.transaction-events")
+record TransactionEventProperties(String topic, Reconciliation reconciliation, Endpoint notificationService) {
+
+    // lag: 이만큼 지난 전표만 확인한다. maxWindow: 한 번에 확인하는 구간의 최대 길이
+    record Reconciliation(Duration lag, Duration maxWindow) {}
+
+    record Endpoint(String baseUrl, Duration connectTimeout, Duration readTimeout) {}
+}
```

**왜:** 토픽, 대사 lag·구간, 알림 서비스 주소.

### `account-service/src/main/java/com/pocketbank/account/domain/TransactionEventConfig.java` (새)

```diff
diff --git a/account-service/src/main/java/com/pocketbank/account/domain/TransactionEventConfig.java b/account-service/src/main/java/com/pocketbank/account/domain/TransactionEventConfig.java
new file mode 100644
index 0000000..1b351ec
--- /dev/null
+++ b/account-service/src/main/java/com/pocketbank/account/domain/TransactionEventConfig.java
@@ -0,0 +1,18 @@
+package com.pocketbank.account.domain;
+
+import org.apache.kafka.clients.admin.NewTopic;
+import org.springframework.boot.context.properties.EnableConfigurationProperties;
+import org.springframework.context.annotation.Bean;
+import org.springframework.context.annotation.Configuration;
+import org.springframework.kafka.config.TopicBuilder;
+
+@Configuration(proxyBeanMethods = false)
+@EnableConfigurationProperties(TransactionEventProperties.class)
+class TransactionEventConfig {
+
+    // 로컬·테스트용으로 앱이 토픽을 만든다. 운영에서는 브로커 쪽에서 미리 만든다(파티션·복제 수)
+    @Bean
+    NewTopic transactionPostedTopic(TransactionEventProperties properties) {
+        return TopicBuilder.name(properties.topic()).partitions(3).build();
+    }
+}
```

**왜:** 로컬·테스트용 토픽 생성(파티션 3). 운영은 브로커 쪽에서 만든다.

### `account-service/src/main/java/com/pocketbank/account/domain/TransactionEventSender.java` (새)

```diff
diff --git a/account-service/src/main/java/com/pocketbank/account/domain/TransactionEventSender.java b/account-service/src/main/java/com/pocketbank/account/domain/TransactionEventSender.java
new file mode 100644
index 0000000..1cfd9ab
--- /dev/null
+++ b/account-service/src/main/java/com/pocketbank/account/domain/TransactionEventSender.java
@@ -0,0 +1,27 @@
+package com.pocketbank.account.domain;
+
+import java.util.concurrent.CompletableFuture;
+import org.springframework.kafka.core.KafkaTemplate;
+import org.springframework.kafka.support.SendResult;
+import org.springframework.stereotype.Component;
+import tools.jackson.databind.json.JsonMapper;
+
+// 거래 이벤트를 Kafka 에 보낸다. 키는 거래 번호라 같은 거래를 다시 보내도 같은 파티션으로 간다
+@Component
+class TransactionEventSender {
+
+    private final KafkaTemplate<String, String> kafkaTemplate;
+    private final JsonMapper jsonMapper;
+    private final String topic;
+
+    TransactionEventSender(
+            KafkaTemplate<String, String> kafkaTemplate, JsonMapper jsonMapper, TransactionEventProperties properties) {
+        this.kafkaTemplate = kafkaTemplate;
+        this.jsonMapper = jsonMapper;
+        this.topic = properties.topic();
+    }
+
+    CompletableFuture<SendResult<String, String>> send(TransactionMessage message) {
+        return kafkaTemplate.send(topic, message.transactionId().toString(), jsonMapper.writeValueAsString(message));
+    }
+}
```

**왜:** JSON으로 바꿔 Kafka에 보낸다(커밋 뒤 발행·대사가 같이 쓴다). 키는 거래 번호.

### `account-service/src/main/java/com/pocketbank/account/domain/TransactionEventPublisher.java` (새)

```diff
diff --git a/account-service/src/main/java/com/pocketbank/account/domain/TransactionEventPublisher.java b/account-service/src/main/java/com/pocketbank/account/domain/TransactionEventPublisher.java
new file mode 100644
index 0000000..4bb4057
--- /dev/null
+++ b/account-service/src/main/java/com/pocketbank/account/domain/TransactionEventPublisher.java
@@ -0,0 +1,72 @@
+package com.pocketbank.account.domain;
+
+import java.util.List;
+import java.util.UUID;
+import java.util.concurrent.ArrayBlockingQueue;
+import java.util.concurrent.ThreadPoolExecutor;
+import java.util.concurrent.TimeUnit;
+import org.slf4j.Logger;
+import org.slf4j.LoggerFactory;
+import org.springframework.beans.factory.DisposableBean;
+import org.springframework.stereotype.Component;
+import org.springframework.transaction.event.TransactionalEventListener;
+
+// 커밋된 거래를 Kafka 로 보낸다. 요청 스레드가 아니라 이 발행 전용 스레드에서 보낸다
+// 함정: 요청 스레드에서 보내면 브로커가 멈췄을 때 응답이 메타데이터 대기(max.block.ms)만큼 늦고, 예외가 이미 커밋된 거래를 실패로 답하게 한다
+// 보내지 못한 거래(브로커 장애·큐 넘침·앱 종료)는 누락 대사(TransactionEventReconciliationJob)가 다시 보낸다
+@Component
+class TransactionEventPublisher implements DisposableBean {
+
+    private static final Logger log = LoggerFactory.getLogger(TransactionEventPublisher.class);
+
+    private final TransactionMessages messages;
+    private final TransactionEventSender sender;
+    // 함정: 큐가 차면 버린다. 기다리게 하거나 예외를 던지면 커밋을 마친 요청 스레드가 막히거나 실패로 답한다
+    private final ThreadPoolExecutor executor = new ThreadPoolExecutor(
+            2,
+            2,
+            0,
+            TimeUnit.MILLISECONDS,
+            new ArrayBlockingQueue<>(10_000),
+            Thread.ofPlatform().name("transaction-event-", 0).factory(),
+            (task, pool) -> log.warn(
+                    "transaction event dropped: {}", pool.isShutdown() ? "publisher stopped" : "publish queue full"));
+
+    TransactionEventPublisher(TransactionMessages messages, TransactionEventSender sender) {
+        this.messages = messages;
+        this.sender = sender;
+    }
+
+    // 기본 단계가 AFTER_COMMIT 이다. 롤백된 거래는 여기 오지 않는다
+    @TransactionalEventListener
+    void afterCommit(TransactionPosted posted) {
+        executor.execute(() -> publish(posted.transactionId()));
+    }
+
+    private void publish(UUID transactionId) {
+        try {
+            for (TransactionMessage message : messages.find(List.of(transactionId))) {
+                sender.send(message).whenComplete((result, error) -> {
+                    if (error != null) {
+                        warnNotPublished(transactionId, error);
+                    }
+                });
+            }
+        } catch (RuntimeException e) {
+            warnNotPublished(transactionId, e);
+        }
+    }
+
+    private static void warnNotPublished(UUID transactionId, Throwable error) {
+        log.warn(
+                "transaction event not published transactionId={} error={}",
+                transactionId,
+                error.getClass().getSimpleName());
+    }
+
+    @Override
+    public void destroy() throws InterruptedException {
+        executor.shutdown();
+        executor.awaitTermination(5, TimeUnit.SECONDS);
+    }
+}
```

**왜:** - `@TransactionalEventListener`(기본 AFTER_COMMIT): 롤백된 거래는 오지 않는다
- 요청 스레드가 아니라 전용 스레드 2개에서 보낸다. 요청 스레드에서 보내면 브로커가 멈췄을 때 응답이 메타데이터 대기만큼 늦고, 예외가 이미 커밋된 거래를 실패로 답하게 한다(사용자 조건: 발행 실패가 커밋된 거래에 영향 없음)
- 큐가 차면 버린다(로그만): 막거나 던지면 커밋을 마친 요청이 기다리거나 실패로 답한다. 로그는 "큐가 참"과 "발행기가 멈춤(종료 중)"을 나눠 적는다(외부 리뷰)
- `@Async`·실행기 빈을 쓰지 않는 이유: 실행기를 빈으로 두면 Boot 기본 `applicationTaskExecutor`가 꺼진다
- 커밋된 행을 다시 읽어 보낸다: 거래 1건마다 조회 1번이 더 들지만, 메시지가 대사와 같은 내용이고 커밋 전 발행이면 행이 안 보여 아무것도 안 나간다(돌연변이로 확인)

### `account-service/src/main/java/com/pocketbank/account/domain/TransactionEventCursor.java` (새)

```diff
diff --git a/account-service/src/main/java/com/pocketbank/account/domain/TransactionEventCursor.java b/account-service/src/main/java/com/pocketbank/account/domain/TransactionEventCursor.java
new file mode 100644
index 0000000..a8e21b3
--- /dev/null
+++ b/account-service/src/main/java/com/pocketbank/account/domain/TransactionEventCursor.java
@@ -0,0 +1,39 @@
+package com.pocketbank.account.domain;
+
+import java.time.Instant;
+import java.time.OffsetDateTime;
+import java.time.ZoneOffset;
+import org.springframework.jdbc.core.simple.JdbcClient;
+import org.springframework.stereotype.Component;
+import org.springframework.transaction.annotation.Transactional;
+
+// 누락 대사가 어디까지 확인했는지. JdbcClient 인 이유: 엔티티가 없는 한 행짜리 표다
+// 함정: 커넥션 자동 커밋이 꺼져 있어 트랜잭션 없이 UPDATE 하면 반납 때 롤백된다
+@Component
+class TransactionEventCursor {
+
+    private final JdbcClient jdbcClient;
+
+    TransactionEventCursor(JdbcClient jdbcClient) {
+        this.jdbcClient = jdbcClient;
+    }
+
+    @Transactional(readOnly = true)
+    Instant checkedUntil() {
+        return jdbcClient
+                .sql("SELECT checked_until FROM transaction_event_reconciliation WHERE id = 1")
+                .query(OffsetDateTime.class)
+                .single()
+                .toInstant();
+    }
+
+    // 앞으로만 간다
+    @Transactional
+    void advanceTo(Instant checkedUntil) {
+        jdbcClient
+                .sql("UPDATE transaction_event_reconciliation SET checked_until = :to"
+                        + " WHERE id = 1 AND checked_until < :to")
+                .param("to", OffsetDateTime.ofInstant(checkedUntil, ZoneOffset.UTC))
+                .update();
+    }
+}
```

**왜:** 커서 한 행 읽기·앞으로만 옮기기. 커넥션 자동 커밋이 꺼져 있어 UPDATE는 트랜잭션 메서드로 둔다.

### `account-service/src/main/java/com/pocketbank/account/domain/NotificationReceipts.java` (새)

```diff
diff --git a/account-service/src/main/java/com/pocketbank/account/domain/NotificationReceipts.java b/account-service/src/main/java/com/pocketbank/account/domain/NotificationReceipts.java
new file mode 100644
index 0000000..cceef92
--- /dev/null
+++ b/account-service/src/main/java/com/pocketbank/account/domain/NotificationReceipts.java
@@ -0,0 +1,45 @@
+package com.pocketbank.account.domain;
+
+import com.pocketbank.shared.ApiResponse;
+import com.pocketbank.shared.ServiceClients;
+import java.util.ArrayList;
+import java.util.HashSet;
+import java.util.List;
+import java.util.Set;
+import java.util.UUID;
+import org.springframework.core.ParameterizedTypeReference;
+import org.springframework.stereotype.Component;
+import org.springframework.web.client.RestClient;
+
+// 알림 서비스가 받은 거래 번호를 묻는다(누락 대사용)
+@Component
+class NotificationReceipts {
+
+    private static final ParameterizedTypeReference<ApiResponse<Received>> RECEIVED =
+            new ParameterizedTypeReference<>() {};
+
+    private final RestClient restClient;
+
+    NotificationReceipts(TransactionEventProperties properties) {
+        TransactionEventProperties.Endpoint endpoint = properties.notificationService();
+        this.restClient = ServiceClients.create(endpoint.baseUrl(), endpoint.connectTimeout(), endpoint.readTimeout());
+    }
+
+    Set<UUID> received(List<UUID> transactionIds) {
+        Set<UUID> received = new HashSet<>();
+        for (int from = 0; from < transactionIds.size(); from += TransactionMessages.CHUNK) {
+            List<UUID> chunk =
+                    transactionIds.subList(from, Math.min(from + TransactionMessages.CHUNK, transactionIds.size()));
+            received.addAll(ServiceClients.data(restClient
+                            .post()
+                            .uri("/internal/notifications/received")
+                            .body(new Received(new ArrayList<>(chunk)))
+                            .retrieve()
+                            .body(RECEIVED))
+                    .transactionIds());
+        }
+        return received;
+    }
+
+    private record Received(List<UUID> transactionIds) {}
+}
```

**왜:** 알림 서비스에 받은 거래 번호를 500개씩 묻는다.

### `account-service/src/main/java/com/pocketbank/account/domain/TransactionEventReconciliationJob.java` (새)

```diff
diff --git a/account-service/src/main/java/com/pocketbank/account/domain/TransactionEventReconciliationJob.java b/account-service/src/main/java/com/pocketbank/account/domain/TransactionEventReconciliationJob.java
new file mode 100644
index 0000000..f8f5f17
--- /dev/null
+++ b/account-service/src/main/java/com/pocketbank/account/domain/TransactionEventReconciliationJob.java
@@ -0,0 +1,103 @@
+package com.pocketbank.account.domain;
+
+import java.time.Clock;
+import java.time.Duration;
+import java.time.Instant;
+import java.util.List;
+import java.util.Set;
+import java.util.UUID;
+import java.util.concurrent.CompletableFuture;
+import java.util.concurrent.ExecutionException;
+import java.util.concurrent.TimeUnit;
+import java.util.concurrent.TimeoutException;
+import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
+import org.slf4j.Logger;
+import org.slf4j.LoggerFactory;
+import org.springframework.beans.factory.annotation.Value;
+import org.springframework.scheduling.annotation.Scheduled;
+import org.springframework.stereotype.Component;
+
+// 커밋 뒤 발행에서 빠진 거래 이벤트를 찾아 다시 보낸다. 원장이 정답이고, 알림 서비스가 받은 기록과 대조한다
+// 함정: 전표 번호·posted_at 은 커밋 순서가 아니다. 지금까지를 확인하고 넘어가면 그 구간에서 늦게 커밋된 전표를 영영 건너뛴다
+//       posted_at 은 트랜잭션 안에서 정해지고 트랜잭션은 상한 안에 끝나므로, 그보다 오래 지난 구간(lag)만 본다
+// 구간마다 한 번만 확인한다. 다시 보낸 뒤 알림 서비스가 처리하지 못한 것(DLT)은 이 작업이 다시 보지 않는다
+@Component
+class TransactionEventReconciliationJob {
+
+    private static final Logger log = LoggerFactory.getLogger(TransactionEventReconciliationJob.class);
+    private static final int LOGGED_IDS = 20;
+
+    private final TransactionEventCursor cursor;
+    private final TransactionMessages messages;
+    private final NotificationReceipts notificationReceipts;
+    private final TransactionEventSender sender;
+    private final AccountAlerts alerts;
+    private final Clock clock;
+    private final Duration lag;
+    private final Duration maxWindow;
+
+    TransactionEventReconciliationJob(
+            TransactionEventCursor cursor,
+            TransactionMessages messages,
+            NotificationReceipts notificationReceipts,
+            TransactionEventSender sender,
+            AccountAlerts alerts,
+            Clock clock,
+            TransactionEventProperties properties,
+            @Value("${spring.transaction.default-timeout}") Duration transactionTimeout) {
+        this.cursor = cursor;
+        this.messages = messages;
+        this.notificationReceipts = notificationReceipts;
+        this.sender = sender;
+        this.alerts = alerts;
+        this.clock = clock;
+        this.lag = properties.reconciliation().lag();
+        this.maxWindow = properties.reconciliation().maxWindow();
+        requireLagCoversCommit(lag, transactionTimeout);
+    }
+
+    // 트랜잭션은 마지막 문장이 상한 직전이어도 그 뒤 유휴(idle_in_transaction_session_timeout, 상한과 같게 둔다)까지
+    // 커밋이 늦을 수 있다. 상한의 두 배보다 길어야 한다
+    static void requireLagCoversCommit(Duration lag, Duration transactionTimeout) {
+        if (lag.compareTo(transactionTimeout.multipliedBy(2)) <= 0) {
+            throw new IllegalStateException("transaction event reconciliation lag (" + lag
+                    + ") must exceed twice the transaction timeout (" + transactionTimeout + ")");
+        }
+    }
+
+    @Scheduled(cron = "${pocketbank.transaction-events.reconciliation.cron}", zone = "Asia/Seoul")
+    @SchedulerLock(name = "transaction-event-reconciliation", lockAtMostFor = "PT5M")
+    void run() throws InterruptedException, ExecutionException, TimeoutException {
+        Instant from = cursor.checkedUntil();
+        Instant settled = Instant.now(clock).minus(lag);
+        Instant to = settled.isBefore(from.plus(maxWindow)) ? settled : from.plus(maxWindow);
+        if (!to.isAfter(from)) {
+            return;
+        }
+        List<UUID> posted = messages.postedBetween(from, to);
+        if (!posted.isEmpty()) {
+            Set<UUID> received = notificationReceipts.received(posted);
+            republish(posted.stream().filter(id -> !received.contains(id)).toList());
+        }
+        cursor.advanceTo(to);
+    }
+
+    // 다 보낸 뒤에야 구간을 넘긴다. 하나라도 실패하면 예외로 끝나 다음 실행이 같은 구간을 다시 본다
+    // 한꺼번에 보내고 함께 기다린다. 하나씩 기다리면 브로커가 느릴 때 잠금(lockAtMostFor)을 넘겨 다른 인스턴스와 겹친다
+    private void republish(List<UUID> missing) throws InterruptedException, ExecutionException, TimeoutException {
+        if (missing.isEmpty()) {
+            return;
+        }
+        for (int from = 0; from < missing.size(); from += TransactionMessages.CHUNK) {
+            List<UUID> chunk = missing.subList(from, Math.min(from + TransactionMessages.CHUNK, missing.size()));
+            CompletableFuture<?>[] sends =
+                    messages.find(chunk).stream().map(sender::send).toArray(CompletableFuture[]::new);
+            CompletableFuture.allOf(sends).get(30, TimeUnit.SECONDS);
+        }
+        log.warn(
+                "transaction events republished count={} first={}",
+                missing.size(),
+                missing.subList(0, Math.min(LOGGED_IDS, missing.size())));
+        alerts.reportTransactionEventsRepublished(missing.size());
+    }
+}
```

**왜:** - 원장(커밋된 전표)과 알림 서비스의 받은 기록을 대조해 빠진 것만 다시 보내고, 다 보낸 뒤에야 커서를 넘긴다. 알림 서비스가 답하지 않거나 재발행이 실패하면 같은 구간을 다음에 다시 본다
- **커서 함정(사용자 지적)**: 전표 번호·`posted_at`은 커밋 순서가 아니다. "지금까지"를 확인하고 넘어가면 그 구간에서 늦게 커밋된 전표를 영영 건너뛴다. `posted_at`은 트랜잭션 안에서 정해지고 트랜잭션은 상한 안에 커밋되므로, 그보다 오래 지난 구간(lag)만 본다
- lag 시작 검사: 마지막 문장이 상한 직전이어도 그 뒤 유휴 상한(`idle_in_transaction_session_timeout`, 상한과 같은 10초)까지 커밋이 늦을 수 있어 상한의 두 배보다 길어야 한다(처음엔 한 배 → 비판 리뷰)
- 재발행은 500개씩 한꺼번에 보내고 함께 기다린다(하나씩 기다리면 브로커가 느릴 때 잠금 5분을 넘겨 다른 인스턴스와 겹친다, 리뷰). 로그에는 거래 번호를 20개까지만
- 구간은 한 번만 본다: 다시 보낸 뒤 알림 서비스가 DLT로 보낸 것은 이 작업이 다시 보지 않는다(운영에서 DLT 재처리, 사용자 결정)

### `common-web/build.gradle.kts`

```diff
diff --git a/hyunsu/common-web/build.gradle.kts b/hyunsu/common-web/build.gradle.kts
index d92e791..e162d9c 100644
--- a/hyunsu/common-web/build.gradle.kts
+++ b/hyunsu/common-web/build.gradle.kts
@@ -25,10 +25,13 @@ dependencies {
     // 예약 작업 잠금. 잠금 설정(SchedulerLockConfig)은 DB 가 있는 서비스에서만 켜진다
     api("net.javacrumbs.shedlock:shedlock-spring:$shedlockVersion")
     implementation("net.javacrumbs.shedlock:shedlock-provider-jdbc-template:$shedlockVersion")
+    // Kafka 를 쓰는 서비스에서만 켜지는 로그 설정(KafkaLogSafetyConfig)
+    compileOnly("org.springframework.boot:spring-boot-kafka")
     testFixturesImplementation("org.assertj:assertj-core")
     testImplementation("org.springframework.boot:spring-boot-starter-webmvc-test")
     testImplementation("org.springframework.boot:spring-boot-resttestclient")
     testImplementation("org.awaitility:awaitility")
     testImplementation("org.wiremock:wiremock-standalone:3.13.1")
+    testImplementation("org.springframework.boot:spring-boot-kafka")
     testRuntimeOnly("org.junit.platform:junit-platform-launcher")
 }
```

**왜:** Kafka 로그 설정을 컴파일만(`compileOnly`) 한다. Kafka 를 쓰는 서비스에서만 켜진다.

### `common-web/src/main/java/com/pocketbank/shared/KafkaLogSafetyConfig.java` (새)

```diff
diff --git a/common-web/src/main/java/com/pocketbank/shared/KafkaLogSafetyConfig.java b/common-web/src/main/java/com/pocketbank/shared/KafkaLogSafetyConfig.java
new file mode 100644
index 0000000..7295a96
--- /dev/null
+++ b/common-web/src/main/java/com/pocketbank/shared/KafkaLogSafetyConfig.java
@@ -0,0 +1,21 @@
+package com.pocketbank.shared;
+
+import org.springframework.boot.autoconfigure.AutoConfiguration;
+import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
+import org.springframework.context.annotation.Bean;
+import org.springframework.kafka.support.LoggingProducerListener;
+import org.springframework.kafka.support.ProducerListener;
+
+// Kafka 를 쓰는 서비스에서 전송 실패 로그에 키·본문을 싣지 않는다(어느 거래인지는 보내는 쪽이 따로 남긴다)
+// 함정: Boot 기본 리스너는 실패할 때 본문 앞 100자를 ERROR 로 남긴다. 거래 이벤트 본문에는 계좌번호가 있다
+@AutoConfiguration(beforeName = "org.springframework.boot.kafka.autoconfigure.KafkaAutoConfiguration")
+@ConditionalOnClass(name = "org.springframework.kafka.support.LoggingProducerListener")
+public class KafkaLogSafetyConfig {
+
+    @Bean
+    ProducerListener<Object, Object> kafkaProducerListener() {
+        LoggingProducerListener<Object, Object> listener = new LoggingProducerListener<>();
+        listener.setIncludeContents(false);
+        return listener;
+    }
+}
```

**왜:** - Kafka 전송이 실패하면 Boot 기본 리스너가 메시지 본문 앞 100자를 ERROR 로그에 남긴다. 거래 이벤트는 필드가 알파벳순이라 계좌번호가 그 안에 들어간다(브로커 장애 동안 모든 건, 알림 서비스 DLT 전송 실패). 테스트로 재현(`payload='{"accountNumber":"100-…"}'`) 후 고침(검증 리뷰)
- 키(거래 번호)도 함께 빠진다. 어느 거래인지는 보내는 쪽 로그에 남는다

### `common-web/src/main/resources/META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports`

```diff
diff --git a/hyunsu/common-web/src/main/resources/META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports b/hyunsu/common-web/src/main/resources/META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports
index 941f8f5..b17375f 100644
--- a/hyunsu/common-web/src/main/resources/META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports
+++ b/hyunsu/common-web/src/main/resources/META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports
@@ -1 +1,2 @@
 com.pocketbank.shared.SchedulerLockConfig
+com.pocketbank.shared.KafkaLogSafetyConfig
```

**왜:** Kafka 로그 설정 자동 설정 등록.

### `docker/postgres/initdb/03-create-notification-db.sh` (새)

```diff
diff --git a/docker/postgres/initdb/03-create-notification-db.sh b/docker/postgres/initdb/03-create-notification-db.sh
new file mode 100755
index 0000000..e28c0de
--- /dev/null
+++ b/docker/postgres/initdb/03-create-notification-db.sh
@@ -0,0 +1,14 @@
+#!/bin/sh
+# 알림 서비스(notification-service) 전용 database 와 계정(소유자 = Flyway, 앱 = 실행)을 만든다
+# 이미 있는 로컬 볼륨에는 자동으로 돌지 않는다: docker compose exec postgres sh /docker-entrypoint-initdb.d/03-create-notification-db.sh
+set -eu
+psql -v ON_ERROR_STOP=1 \
+    -v owner_password="$POSTGRES_NOTIFICATION_PASSWORD" \
+    -v app_password="$POSTGRES_NOTIFICATION_APP_PASSWORD" \
+    --username "$POSTGRES_USER" --dbname "$POSTGRES_DB" <<'SQL'
+CREATE ROLE pocketbank_notification LOGIN PASSWORD :'owner_password' NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION;
+CREATE ROLE pocketbank_notification_app LOGIN PASSWORD :'app_password' NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION;
+CREATE DATABASE pocketbank_notification OWNER pocketbank_notification;
+REVOKE CONNECT ON DATABASE pocketbank_notification FROM PUBLIC;
+GRANT CONNECT ON DATABASE pocketbank_notification TO pocketbank_notification_app;
+SQL
```

**왜:** 알림 서비스 전용 database·계정(소유자 = Flyway, 앱). 다른 서비스 계정은 접속하지 못한다. 이미 있는 로컬 볼륨에는 직접 한 번 돌려야 한다.

### `notification-service/build.gradle.kts` (새)

```diff
diff --git a/notification-service/build.gradle.kts b/notification-service/build.gradle.kts
new file mode 100644
index 0000000..273234b
--- /dev/null
+++ b/notification-service/build.gradle.kts
@@ -0,0 +1,26 @@
+// 알림 서비스(notification-service). 설명은 com.pocketbank.notification 의 package-info
+plugins {
+    id("pocketbank.spring-service")
+}
+
+dependencies {
+    implementation("org.springframework.boot:spring-boot-starter-jdbc")
+    implementation("org.springframework.boot:spring-boot-starter-flyway")
+    implementation("org.flywaydb:flyway-database-postgresql")
+    implementation("org.springframework.boot:spring-boot-starter-kafka")
+    runtimeOnly("org.postgresql:postgresql")
+    testImplementation("org.springframework.boot:spring-boot-starter-flyway-test")
+    testImplementation("org.springframework.boot:spring-boot-testcontainers")
+    testImplementation("org.testcontainers:testcontainers-postgresql")
+    testImplementation("org.testcontainers:testcontainers-kafka")
+}
+
+// 테스트는 모듈 폴더에서 돈다. 저장소 루트에서 돌면 개발자의 .env 를 설정으로 읽는다
+tasks.withType<Test> {
+    systemProperty("pocketbank.initdb", rootProject.file("docker/postgres/initdb").absolutePath)
+}
+
+// bootRun 은 저장소 루트의 .env 를 쓴다
+tasks.bootRun {
+    workingDir = rootDir
+}
```

**왜:** 새 서비스. JDBC(JPA 없음)·Flyway·Kafka.

### `notification-service/src/main/java/com/pocketbank/NotificationServiceApplication.java` (새)

```diff
diff --git a/notification-service/src/main/java/com/pocketbank/NotificationServiceApplication.java b/notification-service/src/main/java/com/pocketbank/NotificationServiceApplication.java
new file mode 100644
index 0000000..5b0ced3
--- /dev/null
+++ b/notification-service/src/main/java/com/pocketbank/NotificationServiceApplication.java
@@ -0,0 +1,15 @@
+package com.pocketbank;
+
+import java.util.TimeZone;
+import org.springframework.boot.SpringApplication;
+import org.springframework.boot.autoconfigure.SpringBootApplication;
+
+@SpringBootApplication
+public class NotificationServiceApplication {
+
+    public static void main(String[] args) {
+        // 서버 OS 시간대(KST 등)를 따르지 않게 UTC 로 고정한다
+        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
+        SpringApplication.run(NotificationServiceApplication.class, args);
+    }
+}
```

**왜:** 다른 서비스와 같은 시작 클래스(UTC 고정).

### `notification-service/src/main/java/com/pocketbank/notification/package-info.java` (새)

```diff
diff --git a/notification-service/src/main/java/com/pocketbank/notification/package-info.java b/notification-service/src/main/java/com/pocketbank/notification/package-info.java
new file mode 100644
index 0000000..04a45f9
--- /dev/null
+++ b/notification-service/src/main/java/com/pocketbank/notification/package-info.java
@@ -0,0 +1,12 @@
+/**
+ * 알림 (notification) — 계정계 거래 이벤트(Kafka)를 받아 계좌별 알림을 남긴다.
+ *
+ * <ul>
+ *   <li>Kafka 는 같은 메시지를 다시 줄 수 있다(최소 한 번). 거래 번호로 받은 기록을 남겨 한 번만 처리한다
+ *   <li>실패 처리는 KafkaErrorHandling. 계정계 누락 대사가 받은 기록을 묻는다
+ * </ul>
+ */
+@ApplicationModule(displayName = "알림 (notification)")
+package com.pocketbank.notification;
+
+import org.springframework.modulith.ApplicationModule;
```

**왜:** 모듈 설명: 최소 한 번 전달이라 거래 번호로 한 번만 처리. 실패 처리는 KafkaErrorHandling 한 곳에 적는다(처음엔 "재시도 뒤 DLT"라고 적어 바뀐 동작과 어긋났다, 비판 리뷰).

### `notification-service/src/main/java/com/pocketbank/notification/TransactionPosted.java` (새)

```diff
diff --git a/notification-service/src/main/java/com/pocketbank/notification/TransactionPosted.java b/notification-service/src/main/java/com/pocketbank/notification/TransactionPosted.java
new file mode 100644
index 0000000..0808b72
--- /dev/null
+++ b/notification-service/src/main/java/com/pocketbank/notification/TransactionPosted.java
@@ -0,0 +1,14 @@
+package com.pocketbank.notification;
+
+import java.math.BigDecimal;
+import java.time.Instant;
+import java.time.LocalDate;
+import java.util.List;
+import java.util.UUID;
+
+// 계정계가 보내는 거래 이벤트(pocketbank.account.transaction-posted). 서비스끼리 타입을 공유하지 않고 받는 쪽이 따로 둔다
+record TransactionPosted(
+        UUID transactionId, String type, Instant postedAt, LocalDate accountingDate, List<Movement> movements) {
+
+    record Movement(String accountNumber, String direction, BigDecimal amount) {}
+}
```

**왜:** 받는 쪽이 따로 둔 메시지 타입.

### `notification-service/src/main/java/com/pocketbank/notification/Notifications.java` (새)

```diff
diff --git a/notification-service/src/main/java/com/pocketbank/notification/Notifications.java b/notification-service/src/main/java/com/pocketbank/notification/Notifications.java
new file mode 100644
index 0000000..8b021dd
--- /dev/null
+++ b/notification-service/src/main/java/com/pocketbank/notification/Notifications.java
@@ -0,0 +1,71 @@
+package com.pocketbank.notification;
+
+import java.time.Instant;
+import java.time.OffsetDateTime;
+import java.time.ZoneOffset;
+import java.util.Collection;
+import java.util.List;
+import java.util.Set;
+import java.util.UUID;
+import java.util.stream.Collectors;
+import org.springframework.jdbc.core.simple.JdbcClient;
+import org.springframework.stereotype.Component;
+import org.springframework.transaction.annotation.Transactional;
+
+// 받은 거래와 계좌별 알림. JdbcClient 인 이유: 받은 기록 선점이 INSERT … ON CONFLICT DO NOTHING 이라 JPA 로 못 쓴다
+@Component
+public class Notifications {
+
+    private final JdbcClient jdbcClient;
+
+    Notifications(JdbcClient jdbcClient) {
+        this.jdbcClient = jdbcClient;
+    }
+
+    // 처음 받은 거래면 받은 기록과 알림을 남기고 true. 이미 받았으면 아무것도 하지 않고 false
+    // 함정: 받은 기록과 알림을 한 트랜잭션에 넣는다. 따로 커밋하면 알림 없이 "받음"만 남아 누락 대사도 다시 보내지 않는다
+    @Transactional
+    boolean record(TransactionPosted posted, Instant now) {
+        int inserted = jdbcClient
+                .sql("INSERT INTO received_transactions (transaction_id, transaction_type, posted_at, received_at)"
+                        + " VALUES (:id, :type, :postedAt, :now) ON CONFLICT DO NOTHING")
+                .param("id", posted.transactionId())
+                .param("type", posted.type())
+                .param("postedAt", utc(posted.postedAt()))
+                .param("now", utc(now))
+                .update();
+        if (inserted == 0) {
+            return false;
+        }
+        for (TransactionPosted.Movement movement : posted.movements()) {
+            jdbcClient
+                    .sql("INSERT INTO notifications (transaction_id, account_number, direction, amount, created_at)"
+                            + " VALUES (:id, :account, :direction, :amount, :now)")
+                    .param("id", posted.transactionId())
+                    .param("account", movement.accountNumber())
+                    .param("direction", movement.direction())
+                    .param("amount", movement.amount())
+                    .param("now", utc(now))
+                    .update();
+        }
+        return true;
+    }
+
+    // 계정계 누락 대사가 묻는다(api)
+    @Transactional(readOnly = true)
+    public Set<UUID> received(Collection<UUID> transactionIds) {
+        if (transactionIds.isEmpty()) {
+            return Set.of();
+        }
+        List<UUID> found = jdbcClient
+                .sql("SELECT transaction_id FROM received_transactions WHERE transaction_id IN (:ids)")
+                .param("ids", transactionIds)
+                .query(UUID.class)
+                .list();
+        return found.stream().collect(Collectors.toSet());
+    }
+
+    private static OffsetDateTime utc(Instant instant) {
+        return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
+    }
+}
```

**왜:** - 받은 기록(`received_transactions`, PK 거래 번호) `INSERT … ON CONFLICT DO NOTHING`으로 처음 받은 것만 알림을 남긴다(소비자 멱등). JdbcClient 인 이유는 이 문장이 JPA로 안 된다
- 받은 기록과 알림을 한 트랜잭션에: 따로 커밋하면 알림 없이 "받음"만 남아 누락 대사도 다시 보내지 않는다
- 시각은 계정계처럼 `OffsetDateTime`(UTC)으로 넘긴다(리뷰)

### `notification-service/src/main/java/com/pocketbank/notification/TransactionEventListener.java` (새)

```diff
diff --git a/notification-service/src/main/java/com/pocketbank/notification/TransactionEventListener.java b/notification-service/src/main/java/com/pocketbank/notification/TransactionEventListener.java
new file mode 100644
index 0000000..84c2c61
--- /dev/null
+++ b/notification-service/src/main/java/com/pocketbank/notification/TransactionEventListener.java
@@ -0,0 +1,81 @@
+package com.pocketbank.notification;
+
+import java.math.BigDecimal;
+import java.time.Clock;
+import java.time.Instant;
+import java.util.Set;
+import org.slf4j.Logger;
+import org.slf4j.LoggerFactory;
+import org.springframework.kafka.annotation.KafkaListener;
+import org.springframework.stereotype.Component;
+import tools.jackson.databind.DeserializationFeature;
+import tools.jackson.databind.json.JsonMapper;
+
+// 계정계 거래 이벤트를 받아 알림을 남긴다. 실패 처리는 KafkaErrorHandling
+@Component
+class TransactionEventListener {
+
+    private static final Logger log = LoggerFactory.getLogger(TransactionEventListener.class);
+
+    // 함정: 보내는 쪽이 필드를 더해도 읽는다. 모르는 필드로 실패하면 배포 순서에 따라 모든 메시지가 DLT 로 간다
+    private static final JsonMapper JSON = JsonMapper.builder()
+            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
+            .build();
+
+    private static final Set<String> DIRECTIONS = Set.of("IN", "OUT");
+    private static final BigDecimal AMOUNT_LIMIT = new BigDecimal("1E19");
+
+    private final Notifications notifications;
+    private final Clock clock;
+
+    TransactionEventListener(Notifications notifications, Clock clock) {
+        this.notifications = notifications;
+        this.clock = clock;
+    }
+
+    @KafkaListener(topics = "${pocketbank.transaction-events.topic}", groupId = "notification-service")
+    void onTransactionPosted(String message) {
+        TransactionPosted posted = JSON.readValue(message, TransactionPosted.class);
+        requireValid(posted);
+        if (notifications.record(posted, Instant.now(clock))) {
+            log.info(
+                    "notifications created transactionId={} count={}",
+                    posted.transactionId(),
+                    posted.movements().size());
+        } else {
+            log.info("duplicate transaction event ignored transactionId={}", posted.transactionId());
+        }
+    }
+
+    // DB 에 닿기 전에 독 메시지를 가린다(KafkaErrorHandling). 길이·자릿수는 received_transactions·notifications 컬럼과 맞춘다
+    private static void requireValid(TransactionPosted posted) {
+        if (posted == null
+                || posted.transactionId() == null
+                || posted.type() == null
+                || posted.type().length() > 30
+                || posted.postedAt() == null
+                || posted.movements() == null) {
+            throw new InvalidTransactionEventException("invalid transaction event");
+        }
+        for (TransactionPosted.Movement movement : posted.movements()) {
+            if (movement == null
+                    || movement.accountNumber() == null
+                    || movement.accountNumber().length() > 20
+                    // 함정: Set.of(..).contains(null) 은 false 가 아니라 NPE 다(NPE 는 끝없이 다시 시도된다)
+                    || movement.direction() == null
+                    || !DIRECTIONS.contains(movement.direction())
+                    || !isWholePositiveAmount(movement.amount())) {
+                throw new InvalidTransactionEventException("invalid transaction event movement");
+            }
+        }
+    }
+
+    // NUMERIC(19, 0): 소수가 있으면 DB 가 말없이 반올림하므로 여기서 막는다
+    // 함정: 자릿수를 precision - scale 로 세면 1E+2147483647 에서 int 가 넘쳐 통과한다. 값으로 비교한다
+    private static boolean isWholePositiveAmount(BigDecimal amount) {
+        return amount != null
+                && amount.signum() > 0
+                && amount.stripTrailingZeros().scale() <= 0
+                && amount.compareTo(AMOUNT_LIMIT) < 0;
+    }
+}
```

**왜:** - `@KafkaListener`. 모르는 필드는 무시한다: 보내는 쪽이 필드를 늘렸을 때 실패하면 배포 순서에 따라 모든 메시지가 DLT로 간다(테스트로 확인)
- **DB에 닿기 전에 메시지를 검사한다**: 빠진 값, 거래 종류 30자·계좌번호 20자, 방향 IN/OUT, 금액은 양의 정수 19자리까지(V1 컬럼과 같다). 어긋나면 `InvalidTransactionEventException` → 바로 DLT
- 왜 DB 앞에서: DB 오류는 일시 장애와 구분할 수 없어 끝없이 다시 시도한다(아래 KafkaErrorHandling). 처음엔 DB 제약 위반(`DataIntegrityViolationException`)을 독 메시지로 봤는데, ① DB 장애 중에 처음 실패한 독 메시지는 "재시도" 판정이 굳어 DB가 돌아온 뒤에도 영원히 막히고(분류는 첫 실패 때 한 번만 정해진다, spring-kafka 바이트코드 확인) ② 계정계가 긴 거래 종류를 새로 만드는 것처럼 배포로 고칠 오류도 DLT로 가 사라졌다(비판 리뷰)
- 금액 소수: `NUMERIC(19, 0)`은 소수를 말없이 반올림해 저장하므로 여기서 막는다. 자릿수는 값으로 비교한다(`precision - scale`로 세면 `1E+2147483647`에서 int가 넘쳐 통과했다, 비판 리뷰·재현 후 고침)
- 방향은 null을 먼저 본다: `Set.of(..).contains(null)`은 false가 아니라 NPE를 던지고, NPE는 재시도 대상이라 `"direction":null` 하나가 파티션을 영구히 멈췄다(비판 리뷰 MUST FIX, 재현 후 고침)
- `IllegalArgumentException` 전체를 독 메시지로 보던 것도 뺐다: 드라이버·코드 버그의 같은 예외도 DLT로 가 알림이 빠진다(비판 리뷰)

### `notification-service/src/main/java/com/pocketbank/notification/InvalidTransactionEventException.java` (새)

```diff
diff --git a/notification-service/src/main/java/com/pocketbank/notification/InvalidTransactionEventException.java b/notification-service/src/main/java/com/pocketbank/notification/InvalidTransactionEventException.java
new file mode 100644
index 0000000..ee5597f
--- /dev/null
+++ b/notification-service/src/main/java/com/pocketbank/notification/InvalidTransactionEventException.java
@@ -0,0 +1,9 @@
+package com.pocketbank.notification;
+
+// 메시지 자체가 잘못됐다(빠진 값·허용하지 않는 값)
+class InvalidTransactionEventException extends RuntimeException {
+
+    InvalidTransactionEventException(String message) {
+        super(message);
+    }
+}
```

**왜:** 메시지 자체가 잘못됐다는 전용 예외. 재시도 안 함 목록에 이것만 넣어, 다른 곳에서 나는 범용 예외가 DLT로 새지 않게 한다.

### `notification-service/src/main/java/com/pocketbank/notification/TransactionEventProperties.java` (새)

```diff
diff --git a/notification-service/src/main/java/com/pocketbank/notification/TransactionEventProperties.java b/notification-service/src/main/java/com/pocketbank/notification/TransactionEventProperties.java
new file mode 100644
index 0000000..5c3f8fc
--- /dev/null
+++ b/notification-service/src/main/java/com/pocketbank/notification/TransactionEventProperties.java
@@ -0,0 +1,22 @@
+package com.pocketbank.notification;
+
+import jakarta.validation.Valid;
+import jakarta.validation.constraints.Min;
+import jakarta.validation.constraints.NotBlank;
+import jakarta.validation.constraints.NotNull;
+import java.time.Duration;
+import org.springframework.boot.context.properties.ConfigurationProperties;
+import org.springframework.validation.annotation.Validated;
+
+// 거래 이벤트 토픽과 처리 실패를 다시 시도하는 설정
+@Validated
+@ConfigurationProperties(prefix = "pocketbank.transaction-events")
+record TransactionEventProperties(
+        @NotBlank String topic, @Valid @NotNull Retry retry) {
+
+    // 간격은 두 배씩 늘려 maxInterval 까지. alertFromAttempt 번째 전달부터 오래 걸린다고 알린다
+    record Retry(
+            @NotNull Duration initialInterval,
+            @NotNull Duration maxInterval,
+            @Min(2) int alertFromAttempt) {}
+}
```

**왜:** 토픽과 재시도 간격·알림 시점. 처음엔 `@Value` 세 개였다 → 프로젝트 규칙(`@ConfigurationProperties` + `@Validated`). 알림 시점(5번째 전달)이 재시도 횟수와 주석으로만 묶여 있던 것도 설정으로(비판 리뷰).

### `notification-service/src/main/java/com/pocketbank/notification/KafkaErrorHandling.java` (새)

```diff
diff --git a/notification-service/src/main/java/com/pocketbank/notification/KafkaErrorHandling.java b/notification-service/src/main/java/com/pocketbank/notification/KafkaErrorHandling.java
new file mode 100644
index 0000000..b4e879f
--- /dev/null
+++ b/notification-service/src/main/java/com/pocketbank/notification/KafkaErrorHandling.java
@@ -0,0 +1,141 @@
+package com.pocketbank.notification;
+
+import com.pocketbank.shared.ErrorReporter;
+import io.sentry.SentryLevel;
+import java.util.Map;
+import java.util.concurrent.ConcurrentHashMap;
+import org.apache.kafka.clients.admin.NewTopic;
+import org.apache.kafka.clients.consumer.ConsumerRecord;
+import org.apache.kafka.common.TopicPartition;
+import org.slf4j.Logger;
+import org.slf4j.LoggerFactory;
+import org.springframework.boot.context.properties.EnableConfigurationProperties;
+import org.springframework.context.annotation.Bean;
+import org.springframework.context.annotation.Configuration;
+import org.springframework.kafka.KafkaException;
+import org.springframework.kafka.config.TopicBuilder;
+import org.springframework.kafka.core.KafkaOperations;
+import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
+import org.springframework.kafka.listener.DeadLetterPublishingRecoverer.HeaderNames.HeadersToAdd;
+import org.springframework.kafka.listener.DefaultErrorHandler;
+import org.springframework.kafka.listener.RetryListener;
+import org.springframework.util.backoff.ExponentialBackOff;
+import tools.jackson.core.JacksonException;
+
+// 처리하지 못한 메시지: 독 메시지(읽을 수 없음·리스너 검사 실패)만 DLT 로 보내고, DB 오류를 포함한 나머지는 끝없이 다시 시도한다
+// 함정: 일시 장애를 예외 종류로 골라내면 목록에서 빠진 장애가 DLT 로 가고, 누락 대사도 다시 보지 않아 알림이 영구히 빠진다.
+//       대신 코드 버그에도 그 소비 스레드의 파티션이 모두 멈추므로 오래 걸리면 알린다
+// 함정: 예외 메시지(읽기 실패한 입력 값 = 계좌번호일 수 있음)를 로그·DLT 헤더에 싣지 않는다
+@Configuration(proxyBeanMethods = false)
+@EnableConfigurationProperties(TransactionEventProperties.class)
+class KafkaErrorHandling {
+
+    private static final Logger log = LoggerFactory.getLogger(KafkaErrorHandling.class);
+
+    static final String DLT_SUFFIX = ".dlt";
+
+    @Bean
+    NewTopic transactionPostedDeadLetterTopic(TransactionEventProperties properties) {
+        return TopicBuilder.name(properties.topic() + DLT_SUFFIX).partitions(1).build();
+    }
+
+    @Bean
+    DefaultErrorHandler kafkaErrorHandler(
+            KafkaOperations<Object, Object> kafkaTemplate,
+            ErrorReporter errorReporter,
+            TransactionEventProperties properties) {
+        TransactionEventProperties.Retry retry = properties.retry();
+        // 파티션을 정하지 않는다(-1). 원래 파티션 번호로 보내면 원래 토픽의 파티션만 늘렸을 때 DLT 전송이 실패해 그 파티션이 막힌다
+        DeadLetterPublishingRecoverer deadLetter = new DeadLetterPublishingRecoverer(
+                kafkaTemplate, (record, error) -> new TopicPartition(record.topic() + DLT_SUFFIX, -1));
+        deadLetter.excludeHeader(HeadersToAdd.EX_MSG, HeadersToAdd.EX_STACKTRACE);
+        ExponentialBackOff untilProcessed =
+                new ExponentialBackOff(retry.initialInterval().toMillis(), 2);
+        untilProcessed.setMaxInterval(retry.maxInterval().toMillis());
+        DefaultErrorHandler handler = new DefaultErrorHandler(
+                (record, error) -> {
+                    deadLetter.accept(record, error);
+                    log.error(
+                            "transaction event dead-lettered key={} error={}",
+                            record.key(),
+                            rootCause(error).getClass().getSimpleName());
+                    errorReporter.reportAlert(
+                            "transaction event dead-lettered", SentryLevel.ERROR, "notification-dead-letter", Map.of());
+                },
+                untilProcessed);
+        handler.addNotRetryableExceptions(JacksonException.class, InvalidTransactionEventException.class);
+        // 장애 중 예외 종류가 바뀌어도(시간 초과 ↔ 접속 실패) 시도 횟수를 이어 센다. 처음부터 세면 알림이 안 가거나 여러 번 간다
+        handler.setResetStateOnExceptionChange(false);
+        DeadLetterFailures deadLetterFailures = new DeadLetterFailures(errorReporter);
+        handler.setRetryListeners(new RetryListener() {
+            @Override
+            public void failedDelivery(ConsumerRecord<?, ?> record, Exception error, int attempt) {
+                signalRetry(record, error, attempt, retry.alertFromAttempt(), errorReporter);
+            }
+
+            @Override
+            public void recoveryFailed(ConsumerRecord<?, ?> record, Exception original, Exception failure) {
+                deadLetterFailures.signal(record, failure);
+            }
+        });
+        handler.setLogLevel(KafkaException.Level.DEBUG);
+        return handler;
+    }
+
+    // 다시 시도가 오래 걸리면 파티션이 멈춘 걸 알 수 있게 한다. 처음 넘어설 때 한 번 알리고, 그 뒤로는 시도마다 로그만
+    static void signalRetry(
+            ConsumerRecord<?, ?> record,
+            Exception error,
+            int attempt,
+            int alertFromAttempt,
+            ErrorReporter errorReporter) {
+        if (attempt < alertFromAttempt) {
+            return;
+        }
+        log.warn(
+                "transaction event still retrying key={} attempt={} error={}",
+                record.key(),
+                attempt,
+                rootCause(error).getClass().getSimpleName());
+        if (attempt == alertFromAttempt) {
+            errorReporter.reportAlert(
+                    "transaction event retrying", SentryLevel.WARNING, "notification-retrying", Map.of());
+        }
+    }
+
+    // DLT 로도 못 보냈다. 컨테이너가 그 메시지를 다시 받아 또 보내므로 시도마다 로그, 알림은 메시지마다 한 번
+    // 함정: 다시 시도하지 않는 메시지는 처리기가 시도 횟수를 남기지 않는다(실패마다 처음). 파티션별로 마지막에 알린 오프셋을 기억한다
+    //       (여러 파티션이 번갈아 실패해도 다시 알리지 않게)
+    static final class DeadLetterFailures {
+
+        private final ErrorReporter errorReporter;
+        private final Map<TopicPartition, Long> lastAlerted = new ConcurrentHashMap<>();
+
+        DeadLetterFailures(ErrorReporter errorReporter) {
+            this.errorReporter = errorReporter;
+        }
+
+        void signal(ConsumerRecord<?, ?> record, Exception failure) {
+            log.error(
+                    "transaction event dead-letter failed key={} error={}",
+                    record.key(),
+                    rootCause(failure).getClass().getSimpleName());
+            Long previous = lastAlerted.put(new TopicPartition(record.topic(), record.partition()), record.offset());
+            if (previous == null || previous != record.offset()) {
+                errorReporter.reportAlert(
+                        "transaction event dead-letter failed",
+                        SentryLevel.ERROR,
+                        "notification-dead-letter-failed",
+                        Map.of());
+            }
+        }
+    }
+
+    private static Throwable rootCause(Throwable error) {
+        Throwable cause = error;
+        while (cause.getCause() != null) {
+            cause = cause.getCause();
+        }
+        return cause;
+    }
+}
```

**왜:** - **독 메시지(읽을 수 없는 JSON·검사 실패)만 바로 DLT, 나머지는 처리될 때까지 다시 시도**(간격 1초부터 두 배씩 30초까지, 사용자 결정)
- 고쳐 온 길: 처음엔 모든 실패를 4번(15초) 뒤 DLT → DB가 잠깐만 멈춰도 이벤트가 DLT로 쏟아지고 대사도 그 구간을 다시 안 봐 알림이 영구히 빠짐(검증 리뷰) → DB 일시 장애로 보이는 예외 종류만 무한 재시도 → 외부 리뷰: 커넥션을 못 얻으면 `CannotCreateTransactionException`(DataAccessException 아님)이라 빠짐(재현 테스트 실패 → 고침) → 비판 리뷰: 잠금 대기 초과(`55P03`)·장애 조치 뒤 읽기 전용(`25006`)·트랜잭션 시간 초과도 목록에 없어 DLT로 감. 목록을 늘리는 방식은 구멍이 계속 나와 분류를 뒤집었다
- 대가: 코드 버그·배포 문제에도 파티션이 멈춘다(소비 스레드 하나라 세 파티션 모두). 그래서 5번째 전달(약 15초)부터 시도마다 WARN(키·원인 예외 종류), Sentry WARNING은 그때 한 번
- `setResetStateOnExceptionChange(false)`: 기본값이면 장애 중 예외 종류가 바뀔 때(시간 초과 ↔ 접속 실패) 시도 횟수를 처음부터 다시 세 알림이 안 가거나 여러 번 간다(비판 리뷰)
- DLT 전송 실패: 컨테이너가 같은 메시지를 다시 받아 또 보낸다. 시도마다 ERROR 로그, Sentry는 메시지마다 한 번. 재시도 안 함 메시지는 처리기가 시도 횟수를 남기지 않아(실패마다 "처음") 파티션별로 마지막에 알린 오프셋을 기억한다(바이트코드 확인). 처음엔 위치 하나만 기억해 두 파티션이 번갈아 실패하면 매번 알렸다(비판 리뷰)
- DLT 파티션을 정하지 않는다(-1, 키로 고름): 원래 파티션 번호로 보내면 원래 토픽 파티션만 늘렸을 때 DLT 전송이 실패해 그 파티션이 막힌다(비판 리뷰). DLT 토픽은 파티션 1
- 예외 메시지(제약 위반의 행 값 = 계좌번호)를 처리기 로그와 DLT 헤더(`EX_MSG`·`EX_STACKTRACE`)에 싣지 않는다. 키·예외 종류만 ERROR로 남긴다
- "DLT로 보냄" 로그·Sentry 알림은 DLT 전송이 끝난 뒤. 처음엔 앞에 있어 전송이 실패해도 알림이 나가고 되풀이됐다(검증 리뷰)

### `notification-service/src/main/java/com/pocketbank/notification/api/NotificationController.java` (새)

```diff
diff --git a/notification-service/src/main/java/com/pocketbank/notification/api/NotificationController.java b/notification-service/src/main/java/com/pocketbank/notification/api/NotificationController.java
new file mode 100644
index 0000000..8817e4c
--- /dev/null
+++ b/notification-service/src/main/java/com/pocketbank/notification/api/NotificationController.java
@@ -0,0 +1,33 @@
+package com.pocketbank.notification.api;
+
+import com.pocketbank.notification.Notifications;
+import com.pocketbank.shared.ApiResponse;
+import jakarta.validation.Valid;
+import jakarta.validation.constraints.NotNull;
+import jakarta.validation.constraints.Size;
+import java.util.List;
+import java.util.UUID;
+import org.springframework.web.bind.annotation.PostMapping;
+import org.springframework.web.bind.annotation.RequestBody;
+import org.springframework.web.bind.annotation.RequestMapping;
+import org.springframework.web.bind.annotation.RestController;
+
+// 알림 서비스 내부 API. 계정계 누락 대사가 받은 거래를 묻는다
+@RestController
+@RequestMapping("/internal/notifications")
+class NotificationController {
+
+    private final Notifications notifications;
+
+    NotificationController(Notifications notifications) {
+        this.notifications = notifications;
+    }
+
+    // 조회지만 번호 목록이 길어 POST 로 받는다
+    @PostMapping("/received")
+    ApiResponse<TransactionIds> received(@Valid @RequestBody TransactionIds request) {
+        return ApiResponse.success(new TransactionIds(List.copyOf(notifications.received(request.transactionIds()))));
+    }
+
+    record TransactionIds(@NotNull @Size(max = 1000) List<@NotNull UUID> transactionIds) {}
+}
```

**왜:** 계정계 누락 대사가 받은 거래 번호를 묻는 내부 API(번호 목록이 길어 POST, 최대 1000개). 한 줄짜리 위임 클래스는 리뷰에서 지웠다.

### `notification-service/src/main/resources/application.yml` (새)

```diff
diff --git a/notification-service/src/main/resources/application.yml b/notification-service/src/main/resources/application.yml
new file mode 100644
index 0000000..b02be9e
--- /dev/null
+++ b/notification-service/src/main/resources/application.yml
@@ -0,0 +1,67 @@
+spring:
+  application:
+    name: notification-service
+
+  # 앱은 권한이 좁은 앱 계정, Flyway 는 테이블 소유자 계정으로 접속한다. 다른 서비스와 다른 database·계정이다
+  datasource:
+    url: jdbc:postgresql://localhost:${POSTGRES_PORT:55432}/pocketbank_notification
+    username: pocketbank_notification_app
+    password: ${POSTGRES_NOTIFICATION_APP_PASSWORD}
+    hikari:
+      auto-commit: false
+      # 이유는 계정계 application.yml 과 같다(락·문장·유휴 트랜잭션 상한을 접속 파라미터로 건다)
+      data-source-properties:
+        options: "-c lock_timeout=3s -c statement_timeout=5s -c idle_in_transaction_session_timeout=10s"
+      connection-timeout: 3000
+      validation-timeout: 1000
+
+  transaction:
+    default-timeout: 10s
+
+  flyway:
+    user: pocketbank_notification
+    password: ${POSTGRES_NOTIFICATION_PASSWORD}
+
+  kafka:
+    bootstrap-servers: ${KAFKA_BOOTSTRAP_SERVERS:localhost:9092}
+    consumer:
+      # 처음 뜰 때(오프셋이 없을 때) 쌓여 있던 이벤트부터 받는다. latest 면 그 사이 거래의 알림이 빠진다
+      auto-offset-reset: earliest
+      properties:
+        # 토픽을 만드는 쪽은 계정계다. 알림이 먼저 구독해 브로커가 파티션 1개로 자동 생성하면 뒤에 3개로 만들지 못한다
+        allow.auto.create.topics: false
+    # DLT 로 보낼 때만 쓴다. 기본값이면 브로커가 없을 때 소비 스레드가 한 레코드에 2분씩 묶인다
+    producer:
+      acks: all
+      properties:
+        max.block.ms: 5000
+        request.timeout.ms: 5000
+        delivery.timeout.ms: 15000
+
+  config:
+    import: optional:file:.env[.properties]
+
+server:
+  # 내부 API. 서비스 간 인증 전이라 이 컴퓨터에서만 받는다. 컨테이너에서는 compose 가 0.0.0.0 으로 연다
+  address: ${NOTIFICATION_SERVICE_BIND:127.0.0.1}
+  port: ${NOTIFICATION_SERVICE_PORT:8083}
+
+logging:
+  pattern:
+    correlation: "[%X{traceId:-}] "
+
+sentry:
+  # 비어 있으면 SDK 가 꺼져 아무것도 보내지 않는다
+  dsn: ${SENTRY_DSN:}
+  environment: ${SENTRY_ENVIRONMENT:local}
+
+pocketbank:
+  trace-id:
+    trust-incoming: true
+  transaction-events:
+    topic: pocketbank.account.transaction-posted
+    retry:
+      initial-interval: 1s
+      max-interval: 30s
+      # 1+2+4+8 = 15초 넘게 다시 시도하면 알린다
+      alert-from-attempt: 5
```

**왜:** - 자기 database·계정, `auto-offset-reset: earliest`(처음 뜰 때 쌓인 이벤트부터), 127.0.0.1 바인드, 포트 8083
- `allow.auto.create.topics: false`: 알림이 먼저 구독하면 브로커가 토픽을 파티션 1개로 자동 생성하고, 뒤에 계정계가 3개로 만들지 못한다(검증 리뷰)
- DLT 전송용 생산자 상한: 기본값이면 브로커가 없을 때 소비 스레드가 한 레코드에 2분씩 묶인다(검증 리뷰)
- 재시도 간격·알림 시점(`retry`)

### `notification-service/src/main/resources/db/migration/V1__create_notifications.sql` (새)

```diff
diff --git a/notification-service/src/main/resources/db/migration/V1__create_notifications.sql b/notification-service/src/main/resources/db/migration/V1__create_notifications.sql
new file mode 100644
index 0000000..ddfd040
--- /dev/null
+++ b/notification-service/src/main/resources/db/migration/V1__create_notifications.sql
@@ -0,0 +1,27 @@
+-- 받은 거래 이벤트(거래 번호가 PK)
+CREATE TABLE received_transactions (
+    transaction_id   UUID        NOT NULL,
+    transaction_type VARCHAR(30) NOT NULL,
+    posted_at        TIMESTAMPTZ NOT NULL,
+    received_at      TIMESTAMPTZ NOT NULL,
+    CONSTRAINT pk_received_transactions PRIMARY KEY (transaction_id)
+);
+
+-- 계좌별 알림. 받은 거래 하나에 돈이 움직인 고객 계좌마다 한 줄
+CREATE TABLE notifications (
+    id             BIGINT GENERATED ALWAYS AS IDENTITY,
+    transaction_id UUID           NOT NULL,
+    account_number VARCHAR(20)    NOT NULL,
+    direction      VARCHAR(3)     NOT NULL,
+    amount         NUMERIC(19, 0) NOT NULL,
+    created_at     TIMESTAMPTZ    NOT NULL,
+    CONSTRAINT pk_notifications PRIMARY KEY (id),
+    CONSTRAINT fk_notifications_transaction
+        FOREIGN KEY (transaction_id) REFERENCES received_transactions (transaction_id),
+    CONSTRAINT ck_notifications_direction CHECK (direction IN ('IN', 'OUT')),
+    CONSTRAINT ck_notifications_amount_positive CHECK (amount > 0)
+);
+
+CREATE INDEX ix_notifications_transaction ON notifications (transaction_id);
+
+GRANT SELECT, INSERT ON received_transactions, notifications TO pocketbank_notification_app;
```

**왜:** 받은 기록(PK = 소비자 멱등 키)과 계좌별 알림, 앱 계정은 SELECT·INSERT만.

### `compose.yaml`

```diff
diff --git a/hyunsu/compose.yaml b/hyunsu/compose.yaml
index fb3851a..723b6eb 100644
--- a/hyunsu/compose.yaml
+++ b/hyunsu/compose.yaml
@@ -1,5 +1,5 @@
-# 로컬 PostgreSQL(서비스별 database)과 가짜 상대 은행. 서비스의 ./gradlew :<서비스>:bootRun 이 띄운다
-# 세 서비스까지 컨테이너로 띄우려면: ./gradlew bootJar && docker compose --profile apps up
+# 로컬 PostgreSQL(서비스별 database)·Kafka·가짜 상대 은행. 서비스는 ./gradlew :<서비스>:bootRun 으로 띄운다
+# 서비스까지 컨테이너로 띄우려면: ./gradlew bootJar && docker compose --profile apps up
 services:
   postgres:
     # 테스트(TestcontainersConfiguration)와 같은 이미지여야 한다
@@ -12,6 +12,8 @@ services:
       # 대외계 database 의 소유자(Flyway)·앱 계정 비밀번호(02-create-interbank-db.sh)
       POSTGRES_INTERBANK_PASSWORD: ${POSTGRES_INTERBANK_PASSWORD:?.env 에 POSTGRES_INTERBANK_PASSWORD 를 넣으세요(.env.example 참고)}
       POSTGRES_INTERBANK_APP_PASSWORD: ${POSTGRES_INTERBANK_APP_PASSWORD:?.env 에 POSTGRES_INTERBANK_APP_PASSWORD 를 넣으세요(.env.example 참고)}
+      POSTGRES_NOTIFICATION_PASSWORD: ${POSTGRES_NOTIFICATION_PASSWORD:?.env 에 POSTGRES_NOTIFICATION_PASSWORD 를 넣으세요(.env.example 참고)}
+      POSTGRES_NOTIFICATION_APP_PASSWORD: ${POSTGRES_NOTIFICATION_APP_PASSWORD:?.env 에 POSTGRES_NOTIFICATION_APP_PASSWORD 를 넣으세요(.env.example 참고)}
       # TZ 는 DB 를 처음 만들 때(initdb)만 서버 설정에 들어간다
       TZ: UTC
       PGTZ: UTC
@@ -48,7 +50,29 @@ services:
     ports:
       - '127.0.0.1:18080:8080'
 
-  # 세 서비스(profile apps). 계정계·대외계 내부 API 는 포트를 밖에 열지 않는다(서비스 간 인증 전). 채널계만 연다
+  # 거래 이벤트(계정계 → 알림). 브로커 하나(KRaft, ZooKeeper 없음)
+  # 리스너 둘: 이 컴퓨터의 bootRun 은 localhost:9092, compose 안의 서비스는 kafka:19092 로 붙는다
+  kafka:
+    image: 'apache/kafka:4.2.0'
+    environment:
+      KAFKA_NODE_ID: 1
+      KAFKA_PROCESS_ROLES: broker,controller
+      KAFKA_LISTENERS: HOST://:9092,INTERNAL://:19092,CONTROLLER://:9093
+      KAFKA_ADVERTISED_LISTENERS: HOST://localhost:9092,INTERNAL://kafka:19092
+      KAFKA_LISTENER_SECURITY_PROTOCOL_MAP: HOST:PLAINTEXT,INTERNAL:PLAINTEXT,CONTROLLER:PLAINTEXT
+      KAFKA_INTER_BROKER_LISTENER_NAME: INTERNAL
+      KAFKA_CONTROLLER_LISTENER_NAMES: CONTROLLER
+      KAFKA_CONTROLLER_QUORUM_VOTERS: 1@localhost:9093
+      # 브로커가 하나라 내부 토픽 복제 수를 1로 둔다
+      KAFKA_OFFSETS_TOPIC_REPLICATION_FACTOR: 1
+      KAFKA_TRANSACTION_STATE_LOG_REPLICATION_FACTOR: 1
+      KAFKA_TRANSACTION_STATE_LOG_MIN_ISR: 1
+    labels:
+      org.springframework.boot.ignore: true
+    ports:
+      - '127.0.0.1:9092:9092'
+
+  # 서비스(profile apps). 계정계·대외계 내부 API 는 포트를 밖에 열지 않는다(서비스 간 인증 전). 채널계만 연다
   account-service:
     profiles: ['apps']
     image: 'eclipse-temurin:25-jre'
@@ -60,6 +84,8 @@ services:
       POSTGRES_USER: ${POSTGRES_USER}
       POSTGRES_PASSWORD: ${POSTGRES_PASSWORD}
       POSTGRES_APP_PASSWORD: ${POSTGRES_APP_PASSWORD}
+      KAFKA_BOOTSTRAP_SERVERS: kafka:19092
+      POCKETBANK_NOTIFICATION_SERVICE_URL: http://notification-service:8083
       SENTRY_DSN: ${SENTRY_DSN:-}
       SENTRY_ENVIRONMENT: ${SENTRY_ENVIRONMENT:-local}
     volumes:
@@ -69,6 +95,8 @@ services:
     depends_on:
       postgres:
         condition: service_healthy
+      kafka:
+        condition: service_started
 
   interbank-service:
     profiles: ['apps']
@@ -108,5 +136,27 @@ services:
     ports:
       - '127.0.0.1:${CHANNEL_SERVICE_PORT:-8080}:8080'
 
+  notification-service:
+    profiles: ['apps']
+    image: 'eclipse-temurin:25-jre'
+    command: ['java', '-Duser.timezone=UTC', '-jar', '/app/notification-service.jar']
+    environment:
+      SPRING_DATASOURCE_URL: jdbc:postgresql://postgres:5432/pocketbank_notification
+      NOTIFICATION_SERVICE_BIND: 0.0.0.0
+      POSTGRES_NOTIFICATION_PASSWORD: ${POSTGRES_NOTIFICATION_PASSWORD}
+      POSTGRES_NOTIFICATION_APP_PASSWORD: ${POSTGRES_NOTIFICATION_APP_PASSWORD}
+      KAFKA_BOOTSTRAP_SERVERS: kafka:19092
+      SENTRY_DSN: ${SENTRY_DSN:-}
+      SENTRY_ENVIRONMENT: ${SENTRY_ENVIRONMENT:-local}
+    volumes:
+      - ./notification-service/build/libs:/app:ro
+    labels:
+      org.springframework.boot.ignore: true
+    depends_on:
+      postgres:
+        condition: service_healthy
+      kafka:
+        condition: service_started
+
 volumes:
   pgdata:
```

**왜:** - Kafka 브로커 하나(KRaft, ZooKeeper 없음). 리스너 둘: 이 컴퓨터의 bootRun은 `localhost:9092`, compose 안 서비스는 `kafka:19092`
- `apps` 프로필에 알림 서비스, 계정계에 Kafka·알림 서비스 주소, postgres에 알림 DB 비밀번호
- 임시 프로젝트로 띄워 이체 → 알림 서비스 기록, 토픽·DLT 토픽 생성을 확인하고 볼륨째 지웠다

### `.env.example`

```diff
diff --git a/hyunsu/.env.example b/hyunsu/.env.example
index 043000c..b695fe7 100644
--- a/hyunsu/.env.example
+++ b/hyunsu/.env.example
@@ -9,6 +9,10 @@ POSTGRES_APP_PASSWORD=
 # 이미 있는 로컬 볼륨에는 계정이 자동으로 생기지 않는다: docker compose exec postgres sh /docker-entrypoint-initdb.d/02-create-interbank-db.sh
 POSTGRES_INTERBANK_PASSWORD=
 POSTGRES_INTERBANK_APP_PASSWORD=
+# 알림 database(pocketbank_notification)의 소유자(Flyway)·앱 계정 비밀번호. 서로 다른 값: openssl rand -hex 16
+# 이미 있는 로컬 볼륨에는: docker compose exec postgres sh /docker-entrypoint-initdb.d/03-create-notification-db.sh
+POSTGRES_NOTIFICATION_PASSWORD=
+POSTGRES_NOTIFICATION_APP_PASSWORD=
 # 로컬 DB 호스트 포트. 빈 값으로 두지 않는다(Spring 은 키가 없을 때만 기본값을 써 접속 주소가 깨진다)
 POSTGRES_PORT=55432
 # 거래 내역 커서 암호화 키: openssl rand -base64 32
```

**왜:** 알림 DB 소유자·앱 계정 비밀번호와 이미 있는 볼륨에 돌릴 스크립트.

### `settings.gradle.kts`

```diff
diff --git a/hyunsu/settings.gradle.kts b/hyunsu/settings.gradle.kts
index 453d4ce..690a184 100644
--- a/hyunsu/settings.gradle.kts
+++ b/hyunsu/settings.gradle.kts
@@ -1,8 +1,8 @@
 rootProject.name = "pocket-bank"
 
-// 서비스 3개와 공통 라이브러리
-include("common-web", "account-service", "interbank-service", "channel-service")
-// 세 서비스를 실제 프로세스로 띄워 서비스 사이를 확인한다
+// 서비스 4개와 공통 라이브러리
+include("common-web", "account-service", "interbank-service", "channel-service", "notification-service")
+// 서비스들을 실제 프로세스로 띄워 서비스 사이를 확인한다
 include("system-test")
 // 로컬 실행용 가짜 상대 은행(타행 송금 규격: docs/changes/14-interbank-recovery.md)
 include("fake-bank")
```

**왜:** 새 모듈.

### `system-test/build.gradle.kts`

```diff
diff --git a/hyunsu/system-test/build.gradle.kts b/hyunsu/system-test/build.gradle.kts
index 2d65140..baf4f03 100644
--- a/hyunsu/system-test/build.gradle.kts
+++ b/hyunsu/system-test/build.gradle.kts
@@ -15,11 +15,13 @@ dependencies {
     testImplementation("org.assertj:assertj-core")
     testImplementation("com.jayway.jsonpath:json-path")
     testImplementation("org.testcontainers:testcontainers-postgresql")
+    testImplementation("org.testcontainers:testcontainers-kafka")
+    testImplementation("org.awaitility:awaitility")
     testImplementation("org.wiremock:wiremock-standalone:3.13.1")
     testRuntimeOnly("org.junit.platform:junit-platform-launcher")
 }
 
-val serviceJars = listOf("account-service", "interbank-service", "channel-service")
+val serviceJars = listOf("account-service", "interbank-service", "channel-service", "notification-service")
 
 tasks.test {
     // 서비스 jar·DB 초기화 스크립트를 입력으로 둔다. 경로만 넘기면 Gradle 이 바뀐 줄 몰라 서비스 코드를 고쳐도 이 테스트를 건너뛴다
```

**왜:** Kafka 컨테이너, 알림 서비스 jar.

### `ROADMAP.md`

```diff
diff --git a/hyunsu/ROADMAP.md b/hyunsu/ROADMAP.md
index 4fabcce..05078fe 100644
--- a/hyunsu/ROADMAP.md
+++ b/hyunsu/ROADMAP.md
@@ -18,7 +18,7 @@
 3. 채널계·계정계·대외계 MSA 분리, 서비스별 DB 소유권 분리(16)
 4. ShedLock으로 예약 작업 중복 실행 막기 ✅ (16d)
 5. Resilience4j와 서비스 간 장애 대응(17) ✅
-6. Transactional Outbox와 Kafka 이벤트 처리(20·21)
+6. Transactional Outbox와 Kafka 이벤트 처리(20·21) ✅ (아웃박스 테이블 대신 커밋 뒤 발행 + 원장 기반 누락 대사, 사용자 결정)
 7. Redisson 분산락
 8. Spring Batch 외부 은행 정산 파일 대사
 9. FEP·금융 공동망 전문 통신(3.5부·3.6부). MSA·Kafka 뒤로 미룬다
@@ -575,14 +575,16 @@ HTTP 타행 송금(13~15)에서 "결과 모름 · 재시도 · 보상"을 먼저
 
 ## 5부 — 동기 호출의 한계를 겪고 비동기로
 
-### 20. 동기 호출 연쇄 문제 재현 → 아웃박스 ⬜
+### 20. 동기 호출 연쇄 문제 재현 → 아웃박스 ✅ (20·21 한 묶음, `20-transaction-events.md`)
 - 개념: 동기 후속 처리(알림·포인트)가 이체를 붙잡는 문제, DB 커밋과 이벤트 발행의 원자성, 아웃박스 테이블 + 발행기
 - 재현: 알림 서비스가 3초 걸리면 이체 응답도 3초 / 커밋 후 발행 직전 서버가 죽으면 이벤트 유실
 - 통과 기준: 이체 응답은 후속 처리와 무관하게 빠르고, 커밋된 거래의 이벤트만 최소 한 번 발행된다
+- 사용자 결정(20): 별도 아웃박스 테이블을 두지 않는다. 거래 커밋 뒤 Kafka 로 발행하고, 빠진 것은 원장 기반 누락 대사(알림 서비스의 받은 기록과 대조, 분 단위)가 다시 보낸다. 받는 쪽은 새 알림 서비스(notification-service). 불필요한 추상화·이벤트 프레임워크는 들이지 않는다
+  - ✅ 커밋 뒤 발행(전용 스레드, 원장에서 다시 읽어 보냄), 누락 대사(posted_at 커서 + 트랜잭션 상한보다 긴 lag), 알림 서비스(받은 기록으로 소비자 멱등, 읽을 수 없거나 검사에 어긋난 메시지만 DLT·나머지는 처리될 때까지 재시도), compose Kafka(KRaft). `20-transaction-events.md`
 
-### 21. Kafka 발행과 소비자 멱등 ⬜
-- 개념: Kafka(Testcontainers), 최소 한 번 전달, 소비자 중복 처리 방지, 파티션 키(계좌 ID)와 순서
-- 재현: 같은 메시지를 두 번 소비 → 알림 두 번·포인트 두 번 적립
+### 21. Kafka 발행과 소비자 멱등 ✅ (20과 한 묶음)
+- 개념: Kafka(Testcontainers), 최소 한 번 전달, 소비자 중복 처리 방지, 파티션 키와 순서(구현은 거래 번호를 키로 써 계좌별 순서를 보장하지 않는다. `20-transaction-events.md` DEFER)
+- 재현: 같은 메시지를 두 번 소비 → 알림 두 번
 - 통과 기준: 같은 메시지를 두 번 받아도 처리는 1번
 
 ---
```

**왜:** 진행 순서 6번·레슨 20·21 완료, 사용자 결정(아웃박스 테이블 없음). 레슨 21 개념 줄: 키가 거래 번호라 계좌별 순서를 보장하지 않는다는 것을 적었다(외부 리뷰). 재현 문구의 "포인트 적립"은 없는 기능이라 뺐다(비판 리뷰).

## 테스트 변경

| 모듈 | 파일 | 변경 |
|---|---|---|
| account | `TransactionEventPublishingTest` (새) | 실제 Kafka: 입금 → 그 거래의 메시지(종류·계좌·IN·금액) / 이체 → 보낸 계좌 OUT·받은 계좌 IN·금액 300 / 전표를 쓴 뒤 롤백된 거래는 메시지 없음 / 메시지는 500개씩 나눠 읽고 501번째도 빠뜨리지 않음 |
| account | `TransactionEventSlowBrokerTest` (새) | 발행이 3초 멈춰도 입금은 1초 안에 끝난다(KafkaTemplate 흉내) |
| account | `TransactionEventReconciliationJobTest` (새) | 트랜잭션 상한 1초·lag 3초로 줄여: 받지 못한 거래를 다시 보내고 커서는 실행 시각 − lag 앞까지만 / 이미 받은 거래는 다시 안 보냄(실제로 물어봤고 구간을 넘겼는지도) / 알림 서비스 500이면 커서 그대로 / 재발행이 실패하면 커서 그대로 / 전표를 쓴 뒤 커밋 전에 대사가 돌아도 그 전표를 다음에 본다 / 밀린 구간은 한 번에 2분만 / 커서는 뒤로 가지 않음 / 받은 기록은 500개씩 묻고 501번째도 / lag 시작 검사(상한 두 배) |
| account | `AccountAlertsTest` | 재발행 알림 수준·fingerprint |
| account | `JournalEntryRepositoryTest` | 저장소 허용 목록에 구간 조회 메서드(조회만) |
| account | `TestcontainersConfiguration` | Kafka 컨테이너. 컨테이너를 `@Bean`이 아니라 JVM에 한 번 띄운다: 이번에 컨텍스트가 늘자 캐시에서 밀려난 컨텍스트가 닫히며 공유 컨테이너를 멈춰 뒤의 테스트가 모두 DB를 잃었다. 알림 DB 비밀번호 |
| account | `application.properties` | 이벤트 대사 cron 끔. 커넥션 풀 `minimum-idle=1`: 캐시된 컨텍스트마다 쉬는 커넥션 10개를 쥐어 DB 최대 접속 수(100)를 넘었다(처음엔 DB 최대 접속 수를 300으로 올렸다가 비판 리뷰에서 "증상만 가린다"는 지적으로 풀 쪽을 고쳤다) |
| interbank | `TestcontainersConfiguration` | 알림 DB 비밀번호(초기화 스크립트가 모두 돈다). 컨테이너를 `@Bean`이 아니라 JVM에 한 번(계정계와 같은 함정, 검증 리뷰) |
| notification | `TransactionEventConsumerTest` (새) | 실제 Kafka·PostgreSQL: 같은 이벤트 두 번 → 알림 2줄(이체)·두 번째는 중복으로 처리 / 모르는 필드가 있어도 읽음 / 읽을 수 없는 메시지는 DLT·Sentry 알림, 다음 메시지는 처리 / 검사에 어긋난 메시지 16가지(null 본문·움직임, 필수값 각각 빠짐, 종류 31자, 계좌번호 21자, 방향 null·이상한 값, 금액 0·소수·20자리·`1E+2147483647`)는 10초 안에 모두 DLT / 받은 거래 API는 받은 번호만 |
| notification | `KafkaErrorHandlingTest` (새) | 재시도가 5번째 전달에 이르면 그때 한 번 알리고 뒤로는 WARN(키·원인 예외 종류, 예외 메시지의 계좌번호 없음) / DLT 전송 실패는 시도마다 로그, 알림은 메시지마다 한 번 / 두 파티션이 번갈아 실패해도 메시지마다 한 번 / 실제 처리기에 접속 실패·시간 초과를 번갈아 8번 넣어도 시도 횟수를 이어 세어 알림 한 번 |
| notification | `TransactionEventRetryTest` (새) | 전용 토픽. 소유자 계정으로 알림 테이블을 `ACCESS EXCLUSIVE` 잠금, 잠금 대기 200ms·간격 0.1~0.5초로 줄여: 잠긴 동안 알림 정확히 한 번·"DLT로 보냄" 없음·DLT 오프셋 0, 풀면 처리 |
| notification | `TestcontainersConfiguration` | 테이블 잠금용 소유자 접속(앱 계정은 LOCK 권한 없음) |
| common-web | `KafkaLogSafetyConfigTest` (새) | Kafka 전송 실패 로그에 본문(계좌번호)이 없다 |
| notification | `ModularityTest`, `TestcontainersConfiguration` (새) | 모듈 검증, 알림 DB·Kafka |
| system-test | `TransactionNotificationTest` (새), `RunningServices` | 서비스 넷 + 실제 Kafka: 채널계로 이체 → 알림 서비스가 그 거래를 받는다(서비스 사이 메시지 형식이 맞는지) |

## 검증

- `./gradlew cleanTest check` 종료 코드 0. 테스트 672개(common-web 51, account 470, interbank 70, channel 61, notification 11, system-test 5, fake-bank 4). 새 모듈도 커버리지 80% 통과
- compose(`--profile apps`)를 임시 프로젝트·임시 env로 띄워 채널계 이체 → 알림 서비스 기록(`notifications created`), 토픽·DLT 토픽 생성 확인, 볼륨째 지움
- 돌연변이(모두 잡힘, 되돌림)
  - 발행: 요청 스레드에서 바로 보냄 → 느린 브로커 테스트 실패 / 커밋 전에 보냄(`@EventListener`) → 입금·이체 테스트 실패(커밋 전 행이 안 보여 아무것도 안 나감)
  - 대사: lag 없이 지금까지 → 지연 커밋·재발행 테스트 실패 / 다시 보내지 않음 / 확인 전에 커서 이동 / 받은 것도 다시 보냄 / 커서를 실행 시각까지 이동 / 재발행 실패를 삼킴 / lag 검사를 한 배로 — 각각 해당 테스트 실패
  - 알림: 받은 기록 확인 없이 알림 / `ON CONFLICT` 제거 / 모르는 필드에 실패 / DLT로 안 보냄 — 각각 해당 테스트 실패
  - 검증 라운드 2에서 더함: 구간 상한 무시 / 커서가 뒤로 감 / 메시지·받은 기록 조회의 마지막 항목 빠뜨림 / 움직임 null 검사 제거 — 각각 해당 테스트 실패
  - 처음 돌연변이 두 개는 잘못 걸었다: `ON CONFLICT`를 코드가 아니라 주석에서 지워 "살아남은" 것처럼 보였고, 커서 단언은 대사 뒤 3초가 흐른 "지금"을 기준으로 잡아 버그가 있어도 통과했다 → 돌연변이를 다시 걸고 단언 기준을 실행 시각으로 고침
- 서브 에이전트 리뷰 1(일반) + 비판 리뷰 2(유실·중복 시나리오 / 설계·테스트 실효성)
  - 반영
    - MUST FIX: 조인 조회를 JdbcClient로 → QueryDSL, 구간 조회는 쿼리 메서드
    - 밀린 구간에서 `IN` 바인드 변수 65,535 초과로 대사가 영구 정지 → 500개씩
    - 재발행을 하나씩 기다려 잠금(5분) 초과·다른 인스턴스와 겹침 → 한꺼번에 보내고 함께 기다림, 구간 10분 → 2분
    - 예약 스레드 2개에 작업 3개 → 3
    - lag 검사가 유휴 트랜잭션 구간을 빠뜨림 → 상한 두 배
    - DLT를 원래 파티션 번호로 보내 파티션 수가 다르면 막힘 → 파티션 미지정
    - 제약 위반을 재시도하고, 처리기 로그에 행 값(계좌번호)이 남음 → 재시도 안 함·처리기 로그 DEBUG
    - 테스트가 증명하지 못함(커서 이동 위치, 재발행 실패, 중복이 정말 중복으로 처리되는지, 시스템 테스트 이름) → 테스트 보강
    - max_connections=300 → 풀 쪽(minimum-idle)으로
    - 한 줄짜리 위임 클래스, 반복 주석, yml 주석 자리, 시각 바인딩 방식 → 정리
  - 반영하지 않음(근거): 메시지 송신기·내부 이벤트·메시지 타입을 합치라는 지적 → 송신기는 발행·대사가 같이 쓰고, 내부 이벤트(거래 번호)와 밖 메시지(계좌 움직임)는 내용이 달라 둔다. `@DomainEvents` 대신 명시 발행 → 전표를 저장하는 곳이 다섯이라 한 곳(엔티티)이 빠뜨리지 않는다. 대신 "한 번만 save" 함정을 주석에 남겼다
- 검증 라운드 2(사용자 요청, 에이전트 4개: 유실·중복 / 알림 서비스·Kafka 설정 / 테스트 / 규칙·보고서·DB)
  - 반영
    - Kafka 전송 실패 로그에 계좌번호(Boot 기본 리스너가 본문 100자를 ERROR로) → `KafkaLogSafetyConfig`. 재현 후 고침
    - DB 일시 장애가 15초를 넘으면 이벤트가 DLT로 쏟아지고 대사도 다시 안 봄 → 일시 장애는 돌아올 때까지 재시도
    - DLT 헤더에 예외 메시지(계좌번호), "DLT로 보냄" 알림이 전송 전에 나감 → 헤더 제외, 순서 바꿈
    - null 원소·null 메시지가 NPE로 재시도돼 파티션을 15초 막음 → 빠진 값으로. 재현 후 고침
    - V30 인덱스가 `CONCURRENTLY` 없이 전표 INSERT를 막음 → V31로 떼고 `CONCURRENTLY`. Flyway 트랜잭션 잠금과 서로 기다려 멈추는 것을 찾아 `transactional-lock: false`
    - 알림이 먼저 구독하면 토픽이 파티션 1개로 자동 생성 → 소비자 자동 생성 끔. 알림 서비스 생산자 상한
    - 테스트가 못 잡던 분기(이미 받은 거래의 대조군, 구간 상한, 500개 경계, 커서 앞으로만, 이체 받는 쪽) → 보강. 대외계 테스트 구성의 컨테이너 함정
    - 반복 주석, `.env.example`의 03 안내, 시계 차이 숫자(50초 → 40초)
  - 반영하지 않음(근거): 롤백 테스트가 리스너 단계를 가리지 못한다는 지적 → 발행기가 커밋된 행을 다시 읽어, 커밋 전 발행이면 입금·이체 테스트가 실패한다(돌연변이로 확인). 롤백 테스트는 "롤백된 거래가 나가지 않음"만 본다
  - DEFER
    - DLT로 간 이벤트: 대사가 구간을 한 번만 봐 다시 보내지 않는다. 이제 DLT에는 독 메시지(읽을 수 없음·DB 앞 검사 실패)만 가지만, 그 거래는 원장에는 있는데 알림이 영구히 없다. DLT 재처리 도구는 운영 레슨에서(사용자 결정: DLT는 운영으로)
    - 큐가 찼을 때 버리는 정책·발행 스레드의 커넥션 경쟁은 테스트하지 않았다
    - 테스트 설정은 트랜잭션 상한을 1초로 줄였지만 유휴 트랜잭션 상한은 10초 그대로라, 테스트 컨텍스트에서는 "lag > 상한 두 배" 전제가 성립하지 않는다(지금 테스트에는 영향 없음)
    - 알림 소비가 lag보다 밀리면(재시작·리밸런스) 대사가 그 구간을 모두 다시 보내고 경고를 낸다. 중복은 소비자가 흡수한다
    - 인스턴스 간 시계 차이: `posted_at`은 쓰는 인스턴스, 구간 끝은 대사 인스턴스 시계다. 40초 넘게 어긋나면(lag 60초 − 커밋이 늦을 수 있는 20초) 커밋 전 전표가 구간 밖으로 밀려 빠진다. 시계가 앞으로 크게 튀어도 같다. 초기 커서(DB `now()`)와 앱 시계 차이만큼 배포 직후 전표도 같다
    - 브로커가 내려간 채 시작하면 토픽 생성(KafkaAdmin) 때문에 기동이 최대 30초 늦다(실패는 아님)
    - 키가 거래 번호라 같은 계좌의 알림 순서가 보장되지 않는다. 알림에 `posted_at`이 없어 받은 순서로 보이면 취소가 입금보다 먼저 보일 수 있다
    - 메시지·DLT·알림 DB에 계좌번호 평문(내부 전송, PLAINTEXT·ACL 없음). 알림 서비스 내부 API 인증 없음(레슨 18)
    - 알림 서비스가 죽으면 대사 작업 예외가 매분 Sentry로 간다
    - 느린 브로커 테스트는 KafkaTemplate 흉내라 실제 메타데이터 대기 경로는 설정(`max.block.ms`)으로만 막는다

- 외부 리뷰 + 검증 라운드 3(비판 에이전트 6개, 두 번씩 돌림): 알림 서비스 실패 처리
  - 외부 리뷰 반영: MUST FIX 커넥션을 못 얻을 때의 예외 모양(재현 테스트 실패 → 통과), SHOULD 재시도가 길어질 때의 신호(5번째 전달부터 WARN, Sentry 한 번), 발행기 버림 로그 문구, ROADMAP 21 키 문구
  - 비판 리뷰에서 "예외 종류 목록" 방식 자체가 막혔다: 잠금 대기 초과·장애 조치 뒤 읽기 전용·트랜잭션 시간 초과가 목록 밖이라 DLT로 갔다. **사용자 결정: 독 메시지만 DLT, 나머지는 끝없이 재시도**
  - 그다음 비판에서 반영: DB 제약 위반을 독 메시지로 보면 DB 장애 중 첫 실패한 독 메시지가 영원히 막힘·배포로 고칠 오류가 DLT로 사라짐 → 검사를 DB 앞(리스너)으로 / `IllegalArgumentException` 전체를 독 메시지로 보던 범위 → 전용 예외 / 예외 종류가 바뀌면 시도 횟수 초기화 → `setResetStateOnExceptionChange(false)` / DLT 전송 실패가 알림 없이·또는 알림 폭주로 되풀이 → 메시지마다 한 번 / `@Value` → `@ConfigurationProperties` / null 방향 NPE(MUST FIX), 금액 지수 오버플로 / 테스트 순서 의존(같은 그룹이 같은 토픽을 읽음) → 전용 토픽 / 테스트 실패 시 잠금이 남음 → finally / 예전 동작 문구·중복 주석·없는 기능("포인트") 문구
  - 돌연변이(모두 잡힘, 되돌림): 재시도 상한 4번 / DB 오류를 독 메시지로 / 검사 실패를 재시도 / 방향·방향 null·소수·자릿수(오버플로)·계좌 길이·종류 길이·postedAt null·양수 검사 각각 빠짐 / 재시도 알림 매번 / DLT 실패 알림 매번·위치 하나만 / 예외 바뀌면 횟수 초기화 / 재시도 신호 연결 빠짐 / 기본 재시도 중에도 신호(처음엔 살아남아 단언 보강)
  - KEEP: 생산자가 실제로 보내는 값(가장 긴 종류 `INTERBANK_TRANSFER` 18자, 계좌 20자, 금액 양의 정수, `1000.00`도 통과)은 모두 검사를 통과한다(비판 리뷰가 계정계 스키마와 대조)
  - DEFER
    - 독 메시지가 아닌데 DB가 매번 거부하는 값(NUL 문자 `22021`, `postedAt` 294277년 이후)은 끝없이 재시도한다. 정상 생산자는 보내지 않고, 알림이 간 뒤 사람이 DLT로 옮긴다(운영 도구는 DLT 재처리와 함께)
    - spring-kafka 기본 치명 목록(`ClassCastException` 등)은 그대로라 그 예외가 나면 DLT로 간다. 지금 리스너 경로에서 날 곳을 찾지 못했다
    - 파티션이 막힌 동안 계정계 대사가 매분 "다시 보냄" 경고를 보낸다(다시 보낸 메시지는 막힌 메시지 뒤에 쌓일 뿐, 풀리면 중복으로 무시)
    - 리밸런스·재시작 뒤 시도 횟수가 1부터라 알림이 다시 간다
    - DLT 전송이 즉시 실패하는 경우(권한 거부 등) 대기 없이 되풀이한다. 브로커 장애는 `max.block.ms` 5초가 간격이 된다
    - 네트워크가 끊겨 DB 응답이 오지 않으면 예외 없이 OS 재전송 한도까지 멈출 수 있다(pgjdbc `socketTimeout` 기본 0, 확인 안 함)

## 실행 방법(이미 있는 로컬 볼륨)

```
# 1) .env 에 POSTGRES_NOTIFICATION_PASSWORD, POSTGRES_NOTIFICATION_APP_PASSWORD 추가(.env.example)
# 2) 알림 DB·계정 만들기(새 볼륨은 자동)
docker compose up -d postgres kafka
docker compose exec postgres sh /docker-entrypoint-initdb.d/03-create-notification-db.sh
# 3) 서비스: 터미널마다 ./gradlew :account-service:bootRun … :notification-service:bootRun
#    또는 ./gradlew bootJar && docker compose --profile apps up
```

## 바뀐 파일

- account-service: `build.gradle.kts`, `application.yml`, `V30__transaction_event_reconciliation.sql`·`V31__index_journal_entries_posted_at.sql`(+`.conf`)(새), `JournalEntryEntity`, `JournalEntryRepository`, `AccountAlerts`, `TransactionPosted`·`TransactionMessage`·`TransactionMessages`·`TransactionEventProperties`·`TransactionEventConfig`·`TransactionEventSender`·`TransactionEventPublisher`·`TransactionEventCursor`·`NotificationReceipts`·`TransactionEventReconciliationJob`(새)
- notification-service(새 모듈 전체)
- common-web: `build.gradle.kts`, `KafkaLogSafetyConfig`(새), 자동 설정 목록
- `docker/postgres/initdb/03-create-notification-db.sh`(새), `compose.yaml`, `.env.example`, `settings.gradle.kts`, `system-test/build.gradle.kts`
- notification-service: `InvalidTransactionEventException`·`TransactionEventProperties`(새, 이번 라운드)
- 테스트: 위 표
- 문서: 이 문서, `ROADMAP.md`

## 남은 작업

- DLT 재처리 도구와 Consumer Lag 모니터링(ROADMAP `[심화]` 메시지 운영)
- 알림을 실제로 보내기(문자·푸시)와 그 실패 처리: 지금은 알림 줄을 남기는 데까지
- 트레이스 ID를 Kafka 헤더로 넘기기(레슨 24)
