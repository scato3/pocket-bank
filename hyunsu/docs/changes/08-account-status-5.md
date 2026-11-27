# 레슨 8 · ⑤ 일일 이체 한도 (레슨 8 완료)

- 범위: 계좌당 하루 이체 한도(`DailyTransferLimit`, 설정 `pocketbank.transfer.daily-limit`), 오류 코드 `DAILY_TRANSFER_LIMIT_EXCEEDED`, 한국 날짜 경계와 동시 이체 테스트
- 상태: 커밋 전
- 설계: 사용자 결정. 이체 보내기만 센다(출금 제외), 계좌당 500만 원, 하루 = 한국 날짜 00:00~24:00(저장은 UTC), 금액은 설정값, 락 안에서 원장으로 집계
- 코드 파일 9개(운영 새 파일 2·`AccountService`·`ErrorCode`·주석만 `AccountRepository`, 설정 `application.yml`, 테스트 `AccountServiceTest`·`AccountConcurrencyTest`·새 `TransferLimitPropertiesTest`·구성 `AccountDomainTestConfig`). 한도를 넘은 이유: 규칙(설정·집계·오류 코드)과 그것을 지키는 재현 테스트(경계·동시성)가 한 묶음이어야 "락 밖 집계"를 재현할 수 있다

---

## 설계 선택

1. **문제:** 계좌마다 하루에 보낼 수 있는 이체 합계를 500만 원으로 막는다. "오늘 보낸 합계"를 어디서 세고, "하루"를 어떻게 자를지가 핵심이다.
2. **추천(구현): 원장에서 집계.** 보내는 계좌를 잠근 뒤, 그 계좌의 이체 전표 차변(보낸 쪽) 고객예금 줄을 한국 오늘 범위 `[한국 자정, 다음 한국 자정)`를 UTC로 바꾼 구간에서 합친다. 조인과 집계가 있어 프로젝트 규칙대로 QueryDSL로 쓴다.
3. **다른 방식**

| 방식 | 장점 | 단점 / 판단 |
|---|---|---|
| 계좌에 `today_transferred`·`today_date` 컬럼을 두고 누적 | 조회가 빠르다(합계를 매번 세지 않는다) | 날짜가 바뀌면 초기화해야 하고, 원장과 같은 사실을 두 곳에 둔다. 어긋나면 어느 쪽이 맞는지 다시 대사해야 한다 |
| 한도 사용 테이블(계좌·날짜·사용액) | 한도 종류(1회·월간·채널별)가 늘 때 맞다 | 지금은 한도가 하나라 과하다 |
| Redis 카운터 | 매우 빠르다 | 별도 저장소라 DB 트랜잭션과 따로 논다. 이체가 롤백돼도 카운터가 남는다 |
| 최근 24시간 / UTC 날짜로 자르기 | 계산이 단순하다 | 은행 한도는 "오늘"이다. 24시간이면 어제 밤 이체가 오늘 한도를 먹고, UTC 날짜면 한국 새벽 0~9시 이체가 어제로 빠진다(테스트로 고정) |

4. **이 프로젝트에서 추천하는 이유:** 원장이 이미 정답이고, 한 계좌의 하루치 이체 줄은 적다. 따로 둔 누적값이 어긋날 일이 없다.
5. **바꿀 시점:** 계좌별 한도 변경·한도 종류가 늘면 한도 테이블로. 계좌 기록이 많이 쌓여 이 합계가 느려지면(아래 DEFER) 인덱스나 일별 집계를 같은 트랜잭션에서 갱신하는 방식으로.

```diff
diff --git a/hyunsu/src/main/java/com/pocketbank/account/domain/AccountRepository.java b/hyunsu/src/main/java/com/pocketbank/account/domain/AccountRepository.java
index e619659..47bede1 100644
--- a/hyunsu/src/main/java/com/pocketbank/account/domain/AccountRepository.java
+++ b/hyunsu/src/main/java/com/pocketbank/account/domain/AccountRepository.java
@@ -13,6 +13,7 @@ interface AccountRepository extends JpaRepository<AccountEntity, Long> {
     // PostgreSQL 에는 SELECT ... FOR NO KEY UPDATE 로 나간다(확인: Hibernate 7.4 테스트 SQL 로그). 같은 계좌를 잠그려는
     // 다른 트랜잭션은 이 트랜잭션이 끝날 때까지 기다렸다가 커밋된 잔액을 읽는다. 원장 INSERT 의 외래 키 검사는 막지 않는다
     // 잔액을 바꾸는 트랜잭션의 첫 조회로 쓴다. 먼저 락 없이 읽으면 영속성 컨텍스트가 그 오래된 엔티티를 돌려준다
+    // (재현: 레슨 8 ⑤에서 이체 전에 계좌를 락 없이 읽자 양방향 이체 테스트의 잔액이 10000 보다 적게 남았다)
     // find 와 By 사이의 ForUpdate 는 이름일 뿐 조건이 아니다. 잠그는 건 @Lock 이다
     @Lock(LockModeType.PESSIMISTIC_WRITE)
     Optional<AccountEntity> findForUpdateByAccountNumber(String accountNumber);
diff --git a/hyunsu/src/main/java/com/pocketbank/account/domain/AccountService.java b/hyunsu/src/main/java/com/pocketbank/account/domain/AccountService.java
index 04be449..6d4d54a 100644
--- a/hyunsu/src/main/java/com/pocketbank/account/domain/AccountService.java
+++ b/hyunsu/src/main/java/com/pocketbank/account/domain/AccountService.java
@@ -15,12 +15,17 @@ public class AccountService {
 
     private final AccountRepository accountRepository;
     private final JournalEntryRepository journalEntryRepository;
+    private final DailyTransferLimit dailyTransferLimit;
     private final Clock clock;
 
     public AccountService(
-            AccountRepository accountRepository, JournalEntryRepository journalEntryRepository, Clock clock) {
+            AccountRepository accountRepository,
+            JournalEntryRepository journalEntryRepository,
+            DailyTransferLimit dailyTransferLimit,
+            Clock clock) {
         this.accountRepository = accountRepository;
         this.journalEntryRepository = journalEntryRepository;
+        this.dailyTransferLimit = dailyTransferLimit;
         this.clock = clock;
     }
 
@@ -76,6 +81,9 @@ public class AccountService {
         sender.requireCanSend();
         receiver.requireCanReceiveTransfer();
         BigDecimal won = sender.withdraw(amount);
+        // 한도는 보내는 계좌를 잠근 뒤 센다. 락 전에 세면 동시 이체가 모두 같은 "오늘 보낸 합계"를 읽어 한도를 넘는다
+        // (재현 기록: docs/changes/08-account-status-5.md)
+        dailyTransferLimit.check(sender.getId(), won);
         receiver.deposit(won);
         journalEntryRepository.save(
                 JournalEntryEntity.transfer(sender.getId(), receiver.getId(), won, Instant.now(clock)));
diff --git a/hyunsu/src/main/java/com/pocketbank/shared/ErrorCode.java b/hyunsu/src/main/java/com/pocketbank/shared/ErrorCode.java
index 2587131..8e7bda2 100644
--- a/hyunsu/src/main/java/com/pocketbank/shared/ErrorCode.java
+++ b/hyunsu/src/main/java/com/pocketbank/shared/ErrorCode.java
@@ -22,6 +22,8 @@ public enum ErrorCode {
     ACCOUNT_CLOSED(HttpStatus.UNPROCESSABLE_CONTENT, "해지된 계좌입니다"),
     // 이체에서 받는 계좌 때문에 거부됐다. ACCOUNT_CLOSED 로 답하면 보내는 사람은 자기 계좌가 해지된 것인지 알 수 없다
     TRANSFER_RECEIVER_CLOSED(HttpStatus.UNPROCESSABLE_CONTENT, "받는 계좌가 해지되어 이체할 수 없습니다"),
+    // 한도 금액은 설정값이라 문구에 숫자를 넣지 않는다
+    DAILY_TRANSFER_LIMIT_EXCEEDED(HttpStatus.UNPROCESSABLE_CONTENT, "하루 이체 한도를 넘어 이체할 수 없습니다"),
     // 같은 계좌의 다른 거래와 겹쳐 처리하지 못했다. 요청 하나가 트랜잭션 하나라 롤백이 보장돼 다시 보내도 된다
     // 여러 트랜잭션으로 나뉘는 흐름(지급 보류 → 송금 등)에서는 앞 단계가 커밋됐을 수 있어 이 코드로 재시도를 안내하지 않는다
     CONCURRENT_TRANSACTION(HttpStatus.CONFLICT, "처리 중인 다른 거래가 있습니다. 잠시 후 다시 시도해 주세요"),
diff --git a/hyunsu/src/main/resources/application.yml b/hyunsu/src/main/resources/application.yml
index 7f84232..ed68423 100644
--- a/hyunsu/src/main/resources/application.yml
+++ b/hyunsu/src/main/resources/application.yml
@@ -32,6 +32,9 @@ spring:
     import: optional:file:.env[.properties]
 
 pocketbank:
+  transfer:
+    # 계좌당 하루(한국 날짜 00:00~24:00)에 보낼 수 있는 이체 합계(원). 출금은 넣지 않는다(레슨 8 사용자 결정)
+    daily-limit: 5000000
   cursor:
     # 거래 내역 커서 암호화 키(Base64, 32바이트). 값은 환경변수로만 준다. 없거나 틀리면 앱이 시작하지 않는다
     key: ${POCKETBANK_CURSOR_KEY:}
diff --git a/hyunsu/src/main/java/com/pocketbank/account/domain/DailyTransferLimit.java b/hyunsu/src/main/java/com/pocketbank/account/domain/DailyTransferLimit.java
new file mode 100644
--- /dev/null
+++ b/hyunsu/src/main/java/com/pocketbank/account/domain/DailyTransferLimit.java
+package com.pocketbank.account.domain;
+
+import com.pocketbank.account.domain.JournalEntryEntity.EntryType;
+import com.pocketbank.account.domain.JournalLineEntity.LedgerAccount;
+import com.pocketbank.account.domain.JournalLineEntity.Side;
+import com.pocketbank.shared.BusinessException;
+import com.pocketbank.shared.ErrorCode;
+import com.querydsl.jpa.impl.JPAQueryFactory;
+import jakarta.persistence.EntityManager;
+import java.math.BigDecimal;
+import java.time.Clock;
+import java.time.LocalDate;
+import java.time.ZoneId;
+import java.time.ZonedDateTime;
+import org.springframework.boot.context.properties.EnableConfigurationProperties;
+import org.springframework.stereotype.Component;
+
+// 계좌당 하루 이체 한도. "오늘 보낸 합계"는 원장에서 센다(이체 전표의 보내는 쪽 고객예금 차변 줄)
+// 하루는 한국 날짜다. 저장은 UTC 라 한국 자정을 UTC 시각으로 바꿔 범위를 잡는다(한국은 서머타임이 없다)
+// UTC 날짜로 세면 한국 새벽 0~9시 이체가 어제로 빠지고, 최근 24시간으로 세면 어제 밤 이체가 들어간다(AccountServiceTest)
+@Component
+@EnableConfigurationProperties(TransferLimitProperties.class)
+class DailyTransferLimit {
+
+    private static final ZoneId BANK_ZONE = ZoneId.of("Asia/Seoul");
+    private static final QJournalLineEntity line = QJournalLineEntity.journalLineEntity;
+    private static final QJournalEntryEntity entry = QJournalEntryEntity.journalEntryEntity;
+
+    private final BigDecimal dailyLimit;
+    private final Clock clock;
+    private final JPAQueryFactory queryFactory;
+
+    DailyTransferLimit(TransferLimitProperties properties, Clock clock, EntityManager entityManager) {
+        this.dailyLimit = properties.dailyLimit();
+        this.clock = clock;
+        this.queryFactory = new JPAQueryFactory(entityManager);
+    }
+
+    // 이번 금액을 더해 한도와 같아지는 것까지는 된다
+    void check(long senderAccountId, BigDecimal amount) {
+        ZonedDateTime todayStart = LocalDate.now(clock.withZone(BANK_ZONE)).atStartOfDay(BANK_ZONE);
+        BigDecimal sentToday = queryFactory
+                // OpenFeign QueryDSL 7.7 에는 sum() 이 없고 sumAggregate() 가 같은 타입(BigDecimal)으로 돌려준다(확인: javap)
+                .select(line.amount.sumAggregate())
+                .from(line)
+                .join(line.journalEntry, entry)
+                .where(
+                        line.accountId.eq(senderAccountId),
+                        line.ledgerAccount.eq(LedgerAccount.CUSTOMER_DEPOSIT),
+                        line.side.eq(Side.DEBIT),
+                        entry.entryType.eq(EntryType.TRANSFER),
+                        entry.postedAt.goe(todayStart.toInstant()),
+                        entry.postedAt.lt(todayStart.plusDays(1).toInstant()))
+                .fetchOne();
+        BigDecimal total = (sentToday == null ? BigDecimal.ZERO : sentToday).add(amount);
+        if (total.compareTo(dailyLimit) > 0) {
+            throw new BusinessException(ErrorCode.DAILY_TRANSFER_LIMIT_EXCEEDED);
+        }
+    }
+}
diff --git a/hyunsu/src/main/java/com/pocketbank/account/domain/TransferLimitProperties.java b/hyunsu/src/main/java/com/pocketbank/account/domain/TransferLimitProperties.java
new file mode 100644
--- /dev/null
+++ b/hyunsu/src/main/java/com/pocketbank/account/domain/TransferLimitProperties.java
+package com.pocketbank.account.domain;
+
+import java.math.BigDecimal;
+import org.springframework.boot.context.properties.ConfigurationProperties;
+
+// 설정이 빠지거나 0 이하거나 원 미만 단위가 있으면 첫 이체가 아니라 앱 시작 때 실패한다(금액은 원 단위 정수다)
+@ConfigurationProperties(prefix = "pocketbank.transfer")
+record TransferLimitProperties(BigDecimal dailyLimit) {
+
+    TransferLimitProperties {
+        if (dailyLimit == null
+                || dailyLimit.signum() <= 0
+                || dailyLimit.stripTrailingZeros().scale() > 0) {
+            throw new IllegalArgumentException("pocketbank.transfer.daily-limit must be a positive whole won amount");
+        }
+    }
+}
```

- **QueryDSL 7.7:** `NumberPath.sum()`이 없고 `sumAggregate()`(같은 타입)·`sumBigDecimal()`가 있다(javap로 확인). 처음 `sum()`으로 써서 컴파일 오류가 났다.
- **검사 순서:** 상태 → 금액 형식 → 잔액(`withdraw`) → 한도. 한도 검사에 `withdraw`가 원 단위로 다듬은 금액이 필요해서다. 잔액도 모자라고 한도도 넘으면 고객은 먼저 "잔액 부족"을 보고, 채워서 다시 보내면 "한도 초과"를 본다(ALTERNATIVE: 금액 다듬기를 앞으로 빼면 한도를 먼저 알릴 수 있다).

## 재현 → 수정

| 재현 (실패) | 수정 | 결과 |
|---|---|---|
| 오류 코드·한도가 없어 컴파일 오류 | `DailyTransferLimit` 등 추가(처음에는 **락 전에** 합계를 셈) | 아래 실패 |
| **락 전에 세기:** 100만 원 이체 8건을 동시에 보내자 3건이 거부돼야 하는데 **0건**(8건 모두 성공, 하루 800만 원) | 보내는 계좌를 잠근 뒤 세기 | 정확히 5건 성공·3건 `DAILY_TRANSFER_LIMIT_EXCEEDED` |
| **예상하지 못한 두 번째 버그:** 락 전에 합계를 세려고 계좌를 `findByAccountNumber`(락 없음)로 먼저 읽자, 기존 양방향 이체 테스트가 깨졌다(잔액 10000이 아니라 9200, 다시 돌리면 9000, 8800). 같은 트랜잭션에서 먼저 읽은 엔티티가 영속성 컨텍스트에 남아, 뒤의 `SELECT … FOR UPDATE`가 락은 잡아도 **옛 잔액을 가진 그 엔티티를 그대로 돌려줬다**. 갱신이 사라졌다 | 같은 수정(락 전에 계좌를 읽지 않는다) | 통과. 은행 규칙 `lock-first-query`("락 조회를 트랜잭션의 첫 조회로")를 실제로 재현한 것이다. 함정 설명은 `AccountRepository.findForUpdateByAccountNumber` 주석 한 곳에 재현 사실을 더했다 |
| 새 서비스 테스트 2개가 잔액 0으로 실패(내 실수: 테스트 트랜잭션 안에서 flush 없이 SQL로 잔액을 읽음) | 테스트에 flush | 통과 |

두 번 강제로 다시 돌려 서비스·동시성 테스트가 모두 통과했다.

## 테스트 변경

| 파일 | 테스트 | 확인하는 것 |
|---|---|---|
| `AccountServiceTest` | `오늘_보낸_합계가_하루_한도와_같아질_때까지는_이체되고_넘으면_거부된다` | 300만 + 200만 = 한도와 같음까지 성공, 1원 더 거부, 잔액·원장 그대로 |
| | `출금은_이체_한도에_넣지_않는다` | 출금 600만 뒤 이체 400만 성공 |
| | `한국_자정에_한_이체는_UTC로는_어제여도_오늘_한도에_들어간다` | 한국 자정 정각(11-16 15:00 UTC)의 400만 이체가 오늘로 세져 200만 거부. UTC 날짜로 세거나 자정을 빼면(`>`) 실패 |
| | `한국_날짜로_어제인_이체는_24시간_안이어도_한도에_넣지_않는다` | 한국 어제 23:59:59의 400만은 빼고 500만 성공. 최근 24시간으로 세면 실패 |
| | `오늘_받은_이체는_보낸_합계에_넣지_않는다` | 받은 400만을 세면 한도에 걸린다. 차변만 센다 |
| `AccountConcurrencyTest` | `동시에_이체해도_하루_한도를_넘지_않는다` | 100만 × 8건 동시 → 정확히 3건 거부, 잔액 500만 / 500만 |
| `TransferLimitPropertiesTest`(새 파일) | 한도 설정 검증 | null·0·음수·원 미만(`5000000.5`) 거부, `5000000.00`은 받음 |
| `AccountDomainTestConfig` | 구성 | `DailyTransferLimit` 빈 추가 |

**검사가 실제로 잡는지 확인(일부러 망가뜨려 봄, 확인 뒤 되돌림):** 조회 조건 `>=`를 `>`로 바꾸면 자정 테스트가, `side = DEBIT` 조건을 지우면 받은 이체 테스트가 실패했다.

## 검증

- **`./gradlew check --rerun-tasks`:** 종료 코드 0, 테스트 272개 통과(261 + 11)

| 구분 | 내용 | 처리 |
|---|---|---|
| MUST FIX | 없음. 한국 날짜 범위 `[자정, 다음 자정)`, Clock 주입, 락 안 집계, 보낸 쪽 차변 이체 줄만 집계 | — |
| SHOULD IMPROVE | 서비스 주석의 "락 없이 먼저 읽으면…" 함정이 `AccountRepository`와 겹치고, 숫자(9200)는 실행마다 다르다 | 서비스에는 한도 이유만, 재현 사실은 저장소 주석 한 곳에 "10000보다 적게" |
| SHOULD IMPROVE | `>=`를 `>`로, `side = DEBIT`을 빼도 통과하던 테스트 빈틈 | 자정 정각 테스트, 받은 이체 테스트 추가(위 망가뜨리기로 확인) |
| ALTERNATIVE | 한도 설정에 원 미만 단위(`5000000.5`)가 통과한다 | 거부 + 테스트 |
| ALTERNATIVE | 잔액 부족과 한도 초과가 겹치면 잔액 부족만 먼저 보인다 | 지금 순서 유지(위 설계 선택). 바꾸려면 금액 다듬기를 앞으로 뺀다 |
| DEFER | 성능: 계좌 인덱스로 그 계좌의 모든 줄을 읽고 전표마다 시각을 본다. 기록이 쌓이면 느려지고 락을 쥔 채 돈다(측정 안 함) | `(account_id, posted_at)` 계열 인덱스나 일별 집계 검토. 레슨 11d 성능 심화 |
| DEFER | 이체 취소(정정 전표)가 오늘 합계를 줄이지 못하고, 수수료를 고객예금 차변으로 붙이면 한도에 잡힌다 | 레슨 8a(역분개)·수수료 레슨에서 |

## 바뀐 파일

```
 M ROADMAP.md
 M docs/changes/08-account-status.md
 M src/main/java/com/pocketbank/account/domain/AccountRepository.java   (주석만)
 M src/main/java/com/pocketbank/account/domain/AccountService.java
 M src/main/java/com/pocketbank/shared/ErrorCode.java
 M src/main/resources/application.yml
 M src/test/java/com/pocketbank/account/domain/AccountConcurrencyTest.java
 M src/test/java/com/pocketbank/account/domain/AccountDomainTestConfig.java
 M src/test/java/com/pocketbank/account/domain/AccountServiceTest.java
?? docs/changes/08-account-status-5.md
?? src/main/java/com/pocketbank/account/domain/DailyTransferLimit.java
?? src/main/java/com/pocketbank/account/domain/TransferLimitProperties.java
?? src/test/java/com/pocketbank/account/domain/TransferLimitPropertiesTest.java
```

## 남은 작업

자정 경계 후속(`08-account-status-6.md`): 한도 검사와 전표 기록이 시계를 따로 읽던 것을 고쳤다. 이 문서의 diff는 후속 전 모습이다

레슨 8 완료. 다음은 ROADMAP 순서상 레슨 8a(거래 취소·정정과 역분개, 원장 append-only 강제 포함)
