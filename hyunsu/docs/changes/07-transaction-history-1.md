# 레슨 7 · ① 계정계 거래 내역 조회 (오프셋 페이징 중복 재현 → 커서 페이징, QueryDSL 도입)

- 범위: 계좌의 고객예금 원장 줄을 최근 것부터 한 쪽씩 읽는 `TransactionHistoryQuery`와 결과 값 `TransactionPage`. 인덱스는 ②, 정문·HTTP API는 ③
- 상태: 커밋 전
- 계획: 레슨 7을 ① 계정계 조회 → ② 조회 인덱스 → ③ HTTP API로 나눴다(ROADMAP)
- 사용자 결정: 처음엔 `JdbcClient`로 SQL을 직접 썼다. "복잡한 조회는 QueryDSL로" 결정에 따라 QueryDSL(OpenFeign 포크 7.7)로 바꾸고 CLAUDE.md 기술 결정에 넣었다
- 코드 파일 5개: 운영 `TransactionPage`·`TransactionHistoryQuery`(새 파일), `LedgerReconciliation`(주석만), 설정 `build.gradle.kts`, 테스트 `TransactionHistoryQueryTest`(새 파일). QueryDSL 도입이 사용자 결정으로 중간에 들어와 빌드 설정이 함께 바뀌었다

---

## 운영 코드 (새 파일)

```diff
diff --git a/src/main/java/com/pocketbank/account/TransactionPage.java b/src/main/java/com/pocketbank/account/TransactionPage.java
new file mode 100644
--- /dev/null
+++ b/src/main/java/com/pocketbank/account/TransactionPage.java
@@ -0,0 +1,24 @@
+package com.pocketbank.account;
+
+import java.math.BigDecimal;
+import java.time.Instant;
+import java.util.List;
+
+// 계좌 거래 내역 한 쪽. 계정계가 다른 모듈에 돌려주는 값이라 원장 엔티티를 싣지 않는다
+// nextCursor 는 원장 줄 id(내부 id)다. 은행 전체 거래량을 짐작할 수 있어 외부에 내보낼 모양은 채널계에서 정한다(레슨 7 ③)
+public record TransactionPage(List<Item> items, Long nextCursor) {
+
+    public TransactionPage {
+        items = List.copyOf(items);
+    }
+
+    // 금액은 항상 양수이고 방향은 종류로 나타낸다(원장과 같은 규칙)
+    public record Item(Type type, BigDecimal amount, Instant postedAt) {}
+
+    public enum Type {
+        DEPOSIT,
+        WITHDRAWAL,
+        TRANSFER_IN,
+        TRANSFER_OUT
+    }
+}
diff --git a/src/main/java/com/pocketbank/account/domain/TransactionHistoryQuery.java b/src/main/java/com/pocketbank/account/domain/TransactionHistoryQuery.java
new file mode 100644
--- /dev/null
+++ b/src/main/java/com/pocketbank/account/domain/TransactionHistoryQuery.java
@@ -0,0 +1,85 @@
+package com.pocketbank.account.domain;
+
+import com.pocketbank.account.TransactionPage;
+import com.pocketbank.account.domain.JournalLineEntity.LedgerAccount;
+import com.pocketbank.shared.BusinessException;
+import com.pocketbank.shared.ErrorCode;
+import com.querydsl.core.Tuple;
+import com.querydsl.jpa.impl.JPAQueryFactory;
+import jakarta.persistence.EntityManager;
+import java.util.List;
+import org.springframework.stereotype.Component;
+import org.springframework.transaction.annotation.Transactional;
+
+// 계좌 거래 내역. 고객예금 줄 하나가 거래 한 건이다(이체 전표는 두 계좌에 한 줄씩 있다)
+// 커서 페이징: "이 줄 id 보다 오래된 것"을 읽는다. 오프셋으로 읽으면 쪽을 넘기는 사이 새 거래가 들어올 때 앞 쪽의
+// 마지막 거래가 다음 쪽에 다시 나온다(재현 기록: docs/changes/07-transaction-history-1.md)
+// 줄 id 순서 = 커밋 순서다. 같은 계좌의 줄은 계좌 행을 잠근 트랜잭션만 넣어서(AccountService) 앞 거래가 커밋된 뒤에야
+// 다음 거래가 id 를 받는다. 그래서 커서보다 작은 id 가 나중에 커밋되어 빠지는 일이 없다
+// 함정: DB 가 강제하지 않는 약속이다. 원장 줄을 넣는 새 경로(이자 배치, 정정 전표 등)도 계좌 행을 잠가야 하고,
+// id 생성을 IDENTITY 에서 미리 블록을 받아 두는 SEQUENCE 할당으로 바꾸면 깨진다. 깨지면 거래가 조용히 빠진다
+// AccountService 처럼 계정계 정문(AccountApi)이 부르려고 public 으로 둔다
+@Component
+public class TransactionHistoryQuery {
+
+    static final int MAX_PAGE_SIZE = 100;
+
+    private static final QJournalLineEntity line = QJournalLineEntity.journalLineEntity;
+    private static final QJournalEntryEntity entry = QJournalEntryEntity.journalEntryEntity;
+
+    private final AccountRepository accountRepository;
+    private final JPAQueryFactory queryFactory;
+
+    TransactionHistoryQuery(AccountRepository accountRepository, EntityManager entityManager) {
+        this.accountRepository = accountRepository;
+        this.queryFactory = new JPAQueryFactory(entityManager);
+    }
+
+    // cursor 가 null 이면 최근 거래부터. 한 줄 더 읽어 다음 쪽이 있는지 안다
+    @Transactional(readOnly = true)
+    public TransactionPage findPage(String accountNumber, Long cursor, int size) {
+        // 0 이면 빈 쪽에서 마지막 줄을 꺼내다 실패하고, 음수면 QueryDSL 이 limit 에서 예외를 던진다. 고객 입력 검증은 채널계가 먼저 한다
+        if (size < 1 || size > MAX_PAGE_SIZE) {
+            throw new IllegalArgumentException("size must be between 1 and " + MAX_PAGE_SIZE);
+        }
+        // 읽기만 하므로 락 없이 찾는다(잔액을 바꾸는 곳만 락 조회를 쓴다)
+        long accountId = accountRepository
+                .findByAccountNumber(accountNumber)
+                .orElseThrow(() -> new BusinessException(ErrorCode.ACCOUNT_NOT_FOUND))
+                .getId();
+        List<Tuple> rows = queryFactory
+                .select(line.id, entry.entryType, line.side, line.amount, entry.postedAt)
+                .from(line)
+                .join(line.journalEntry, entry)
+                // where 의 null 조건은 빠진다. 첫 쪽은 커서 조건 없이 나간다
+                .where(
+                        line.accountId.eq(accountId),
+                        line.ledgerAccount.eq(LedgerAccount.CUSTOMER_DEPOSIT),
+                        cursor == null ? null : line.id.lt(cursor))
+                .orderBy(line.id.desc())
+                .limit(size + 1)
+                .fetch();
+        boolean hasNext = rows.size() > size;
+        List<Tuple> page = hasNext ? rows.subList(0, size) : rows;
+        Long nextCursor = hasNext ? page.getLast().get(line.id) : null;
+        List<TransactionPage.Item> items = page.stream()
+                .map(row -> new TransactionPage.Item(
+                        typeOf(row.get(entry.entryType), row.get(line.side)),
+                        row.get(line.amount),
+                        row.get(entry.postedAt)))
+                .toList();
+        return new TransactionPage(items, nextCursor);
+    }
+
+    // default 를 두지 않는다. 전표 종류가 늘면 여기서 컴파일 오류가 나서 내역 조회만 500 이 되는 일을 막는다
+    private static TransactionPage.Type typeOf(JournalEntryEntity.EntryType entryType, JournalLineEntity.Side side) {
+        return switch (entryType) {
+            case DEPOSIT -> TransactionPage.Type.DEPOSIT;
+            case WITHDRAWAL -> TransactionPage.Type.WITHDRAWAL;
+            case TRANSFER ->
+                side == JournalLineEntity.Side.DEBIT
+                        ? TransactionPage.Type.TRANSFER_OUT
+                        : TransactionPage.Type.TRANSFER_IN;
+        };
+    }
+}
```

## 바뀐 파일 (빌드 설정·규칙·주석)

```diff
diff --git a/hyunsu/CLAUDE.md b/hyunsu/CLAUDE.md
--- a/hyunsu/CLAUDE.md
+++ b/hyunsu/CLAUDE.md
@@ -10,6 +10,7 @@ Java + Spring Boot로 은행 서비스를 처음부터 만드는 학습 프로
 - DB: **PostgreSQL**, 로컬은 docker compose + `spring-boot-docker-compose`, 테스트는 Testcontainers + `@ServiceConnection`
 - H2 사용 금지 (락 동작이 다르다)
 - 스키마는 Flyway로만 바꾼다. `ddl-auto`는 `validate`
+- 조회: 단순 조회는 Spring Data 저장소(쿼리 메서드), 조인·동적 조건이 있는 복잡한 조회는 **QueryDSL**(OpenFeign 포크 `io.github.openfeign.querydsl`)로 쓴다. JdbcClient 순수 SQL은 QueryDSL로 표현하기 어려운 경우(엔티티가 없는 테이블, 복잡한 집계)에만 이유를 적고 쓴다. 잠금 조회(`@Lock`)와 DB 함수 호출(`nextval` native `@Query`)은 Spring Data 저장소에 둔다 (레슨 7에서 사용자 결정)
 - 이름 규칙: JPA 엔티티 클래스는 `...Entity`로 끝낸다 (`AccountEntity`). 테이블과 연결된 클래스인 게 이름에서 드러나고, API 응답(`...Response`)·결과(`...Result`)와 섞이지 않는다
 - SQL 표기: 키워드는 대문자(`CREATE TABLE`, `NOT NULL`), 테이블·컬럼·제약 이름은 소문자 snake_case(`account_number`). 따옴표로 감싼 대문자 이름은 쓰지 않는다
 - `open-in-view: false`, 시간은 UTC로 저장 (Hibernate `jdbc.time_zone`, JVM `user.timezone`, DB 컨테이너 모두)
diff --git a/hyunsu/build.gradle.kts b/hyunsu/build.gradle.kts
--- a/hyunsu/build.gradle.kts
+++ b/hyunsu/build.gradle.kts
@@ -23,6 +23,11 @@ repositories {
 // Initializr 가 Boot 4.1.2 에 맞춰 고른 값
 extra["springModulithVersion"] = "2.1.1"
 
+// 복잡한 조회(조인·동적 조건)는 QueryDSL 로 쓴다. 원조 com.querydsl 대신 관리가 이어지는 OpenFeign 포크
+// 7.7(2026-09-23 발표): Hibernate 7.4.10 으로 빌드됐고 Hibernate 의존성은 optional 이라 실행은 Boot 의 7.4.13 을 쓴다
+// 7.8·7.8.2 는 2026-11-26 발표라 레슨 7 시점(2026-11-27)에 너무 새것이었다
+val querydslVersion = "7.7"
+
 dependencies {
     implementation("org.springframework.boot:spring-boot-starter-data-jpa")
     implementation("org.springframework.boot:spring-boot-starter-flyway")
@@ -40,6 +45,12 @@ dependencies {
     testImplementation("org.testcontainers:testcontainers-postgresql")
     testImplementation("org.springframework.boot:spring-boot-resttestclient")
     implementation("org.springframework.modulith:spring-modulith-starter-core")
+    implementation("io.github.openfeign.querydsl:querydsl-jpa:$querydslVersion") {
+        // querydsl-core 가 리액티브 조회용으로 reactor-core 를 끌고 온다(확인: dependencyInsight). JPA 조회는 쓰지 않는다
+        exclude(group = "io.projectreactor")
+    }
+    // 엔티티마다 Q 클래스(QAccountEntity 등)를 컴파일할 때 만든다. jakarta.persistence-api 는 이 jar 가 함께 가져온다
+    annotationProcessor("io.github.openfeign.querydsl:querydsl-apt:$querydslVersion:jpa")
     testImplementation("org.springframework.modulith:spring-modulith-starter-test")
     testRuntimeOnly("org.junit.platform:junit-platform-launcher")
 }
@@ -64,7 +75,8 @@ tasks.bootRun {
 // main() 진입점: @SpringBootTest 는 main() 을 거치지 않고 앱을 띄워서 측정할 수 없다
 // main() 에는 TimeZone.setDefault(UTC) 가 있지만, 테스트 JVM 은 jvmArgs("-Duser.timezone=UTC") 로 같은 효과를 얻는다
 // (그래서 main() 의 시간대 설정을 지워도 테스트는 실패하지 않는다. 운영 실행에서만 의미가 있다)
-val jacocoExcludes = listOf("com/pocketbank/PocketBankApplication.class")
+// Q 클래스: QueryDSL 이 만든 코드라 커버리지에서 뺀다(@Generated 라 JaCoCo 가 알아서 빼지만 의도를 드러내려 적는다)
+val jacocoExcludes = listOf("com/pocketbank/PocketBankApplication.class", "com/pocketbank/**/Q*Entity.class")
 
 tasks.jacocoTestReport {
     dependsOn(tasks.test)
diff --git a/hyunsu/src/main/java/com/pocketbank/account/domain/LedgerReconciliation.java b/hyunsu/src/main/java/com/pocketbank/account/domain/LedgerReconciliation.java
--- a/hyunsu/src/main/java/com/pocketbank/account/domain/LedgerReconciliation.java
+++ b/hyunsu/src/main/java/com/pocketbank/account/domain/LedgerReconciliation.java
@@ -8,6 +8,8 @@ import org.springframework.transaction.annotation.Transactional;
 // 계좌 잔액(accounts.balance)과 원장에서 계산한 잔액을 비교한다. 잔액은 계좌 행에 따로 두므로(레슨 3 원장 정책) 둘이 어긋나면
 // 원장 없이 잔액만 바뀌었거나, 잔액 반영 없이 원장만 남은 것이다. 정기 대사(레슨 11)에서 쓸 예정이다
 // 고객예금 줄은 모두 계좌를 가리키므로(V3 CHECK) 계좌마다 맞으면 고객예금 계정 전체 잔액 = 계좌 잔액 합계도 맞는다
+// QueryDSL 대신 SQL 로 쓴다(CLAUDE.md 조회 규칙의 예외): 계정과목표(ledger_accounts)는 엔티티가 없고, 계좌와 원장 줄은
+// 연관관계가 아니라 account_id 값으로 이어지며, 정상 잔액 방향에 따른 부호 집계(CASE·HAVING)는 SQL 한 문장이 더 읽기 쉽다
 @Component
 class LedgerReconciliation {
 
```

- `TransactionPage`: 종류(`DEPOSIT`·`WITHDRAWAL`·`TRANSFER_IN`·`TRANSFER_OUT`), 양수 금액, 시각(`Instant`). `nextCursor`는 원장 줄 id(내부 id)라 외부 모양은 ③에서 정한다(주석에 적음)
- `TransactionHistoryQuery`: 계좌 찾기는 Spring Data(`findByAccountNumber`, 락 없음), 줄·전표 조인과 커서 조건은 QueryDSL. `where`에 `null`을 넘기면 조건이 빠져 첫 쪽은 커서 조건 없는 SQL이 나간다. 쪽 크기 1~100, `size + 1`건으로 다음 쪽 여부, `default` 없는 enum switch로 종류 변환, `readOnly`
- `build.gradle.kts`: `querydsl-jpa` 7.7과 Q 클래스를 만드는 `querydsl-apt`(`:jpa`). 딸려 오던 `reactor-core`는 뺐다(`dependencyInsight`로 확인, 빼도 테스트 통과). Q 클래스는 커버리지에서 뺀다
- `CLAUDE.md`: 조회 방식 결정(단순 → Spring Data, 복잡 → QueryDSL, SQL은 이유를 적고 예외로)
- `LedgerReconciliation`: 주석만. 새 규칙의 예외로 SQL을 쓰는 이유

## 테스트 변경

| 파일 | 변경 |
|---|---|
| `TransactionHistoryQueryTest` (새 파일) | 입금·출금·이체(보냄)·이체(받음)이 최근 것부터 종류·금액대로, 시각 있음. 상대 계좌에는 같은 이체가 반대 방향으로 |
| | 첫 쪽을 읽은 뒤 새 입금이 들어오고 다음 쪽을 읽어도 300·200·100이 한 번씩만(중복 없음. 누락은 이 테스트로 만들 수 없어 계좌 락 논리로 막는다) |
| | 쪽 크기 0·−1·101·`Integer.MAX_VALUE`는 거부, 100은 허용 |
| | 마지막 쪽에는 다음 커서가 없음(남은 거래가 쪽 크기와 같아도) |
| | 거래가 없으면 빈 쪽, 없는 계좌면 `ACCOUNT_NOT_FOUND` |

## 검증

- 재현: 오프셋 페이징(`OFFSET :offset LIMIT :size`) 첫 버전에서 1개 실패. `["300", "200", "200", "100"]`
- 커서 페이징(JdbcClient SQL)으로 고친 뒤 통과. QueryDSL로 바꾼 뒤에도 같은 테스트가 그대로 통과
- 나간 SQL(테스트 로그): 첫 쪽 `… where jle1_0.account_id=? and jle1_0.ledger_account=? order by jle1_0.id desc fetch first ? rows only`, 다음 쪽은 여기에 `and jle1_0.id<?`
- QueryDSL 7.7 선택 근거(Maven Central): 7.7 발표 2026-09-23, Hibernate 7.4.10 기준. 7.8·7.8.2는 2026-11-26 발표, 8.0은 알파
- `./gradlew check --rerun-tasks` 종료 코드 0, 테스트 172개 통과(실패·에러 0)

### 서브 에이전트 검증

1차(JdbcClient 버전)

| 구분 | 지적 | 처리 |
|---|---|---|
| must-fix | 쪽 크기 0이면 500, 음수·`Integer.MAX_VALUE`면 DB 오류·넘침 | 1~100 범위 검사와 경계 테스트 |
| must-fix | 주석은 "내부 id를 싣지 않는다"인데 `nextCursor`가 원장 줄 id | 주석을 사실대로, 외부 모양은 ③에서 |
| should | `:cursor IS NULL OR …`가 일반 실행 계획에서 인덱스 조건이 못 될 수 있다 | `COALESCE`로 바꿨다가, QueryDSL 전환으로 커서가 없으면 조건 자체가 빠지게 됨 |
| should | "줄 id 순서 = 커밋 순서"가 깨지는 경우가 주석에 없다 | 락 없는 새 원장 경로, SEQUENCE 블록 할당을 함정으로 적음 |
| should | 문자열 switch + `default` | `default` 없는 enum switch |
| should | 테스트 이름 "누락도 없다"가 검증보다 넓다 | "같은 거래가 두 번 나오지 않는다"로 |
| should | `@DataJpaTest` 안이라 `readOnly`가 실제로 적용되지 않는다 | ③ API 테스트에서 함께 확인 |
| nit | 상대 계좌 방향 검증, 재현 출처, `package-info`, 서버 시계 차이 | 테스트 추가·주석·문서. `package-info`는 ③ |

2차(QueryDSL 전환)

| 구분 | 지적 | 처리 |
|---|---|---|
| must-fix | 없음. Hibernate 의존성은 optional이라 Boot 7.4.13 유지, `:jpa` 분류자 정상, `where`의 `null` 무시는 소스로 확인, 공유 `EntityManager` 프록시라 스레드 문제 없음, Q 클래스는 Spotless 대상 밖·Modulith 영향 없음 | — |
| should | "음수면 DB가 LIMIT을 거부한다"는 JdbcClient 시절 설명이다(지금은 QueryDSL이 먼저 예외) | 주석 고침 |
| should | 대사(`LedgerReconciliation`)는 바꾸지 말고 새 규칙대로 이유를 적어라 | 이유 주석 추가 |
| should | ① 묶음 보고서가 JdbcClient 버전이다 | 이 문서를 QueryDSL 버전으로 다시 씀 |
| should | `querydsl-core`가 `reactor-core`를 끌고 오는지 확인 필요 | `dependencyInsight`로 확인(3.8.8이 들어와 있었다) → 제외, 테스트 통과 |
| nit | `annotationProcessor("jakarta.persistence-api")`는 중복 | `dependencies`로 확인하고 지움 |
| nit | Q 클래스 JaCoCo 제외는 `@Generated`라 자동으로도 빠진다 | 의도를 드러내려 두고 주석에 적음 |
| nit | "발표 2주가 안 돼"는 시간이 지나면 낡는다 | 날짜로 적음, Hibernate optional 근거 추가 |
| nit | CLAUDE.md 규칙에 예외 경로(잠금 조회, DB 함수)가 없다 | 추가 |
| nit | 조회 클래스가 늘면 `JPAQueryFactory`를 빈 하나로 | 지금은 하나라 그대로 |

## 바뀐 파일

- `src/main/java/com/pocketbank/account/TransactionPage.java` (새 파일)
- `src/main/java/com/pocketbank/account/domain/TransactionHistoryQuery.java` (새 파일)
- `src/main/java/com/pocketbank/account/domain/LedgerReconciliation.java` (주석만)
- `src/test/java/com/pocketbank/account/domain/TransactionHistoryQueryTest.java` (새 파일)
- `build.gradle.kts`, `CLAUDE.md`, `ROADMAP.md`, `docs/changes/07-transaction-history.md`(새 레슨 문서), 이 문서

## 남은 작업

- ② 조회 인덱스: 계좌별 줄을 id 역순으로 읽는 복합 인덱스, `EXPLAIN`으로 확인
- ③ HTTP API: 정문 `AccountApi`, `GET /api/accounts/{accountNumber}/transactions`, 커서 형식(내부 id 노출), 쪽 크기 검증, `package-info` 공개 타입 목록
