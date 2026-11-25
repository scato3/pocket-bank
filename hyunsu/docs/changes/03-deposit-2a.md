# 레슨 3 · ②-a 원장 엔티티

- 범위: V3 원장 테이블을 다루는 엔티티 2개. 저장소와 실제 DB 저장 테스트는 ②-b, 금액 검증(양수·정수·범위)은 ③에서 재현 후 넣는다
- 검증: `./gradlew check --rerun-tasks` 종료 코드 0, 테스트 54개 통과
- 상태: 커밋 전

---

## 1. `src/main/java/com/pocketbank/account/domain/JournalEntryEntity.java` (새 파일)

```diff
+package com.pocketbank.account.domain;
+
+import com.pocketbank.account.domain.JournalLineEntity.LedgerAccount;
+import com.pocketbank.account.domain.JournalLineEntity.Side;
+import jakarta.persistence.CascadeType;
+import jakarta.persistence.Column;
+import jakarta.persistence.Entity;
+import jakarta.persistence.EnumType;
+import jakarta.persistence.Enumerated;
+import jakarta.persistence.GeneratedValue;
+import jakarta.persistence.GenerationType;
+import jakarta.persistence.Id;
+import jakarta.persistence.OneToMany;
+import jakarta.persistence.Table;
+import java.math.BigDecimal;
+import java.time.Instant;
+import java.time.temporal.ChronoUnit;
+import java.util.ArrayList;
+import java.util.List;
+
+// 원장은 추가만 한다: 만든 뒤 바꾸는 메서드를 두지 않는다. 취소도 반대 방향의 새 전표로 남긴다
+@Entity
+@Table(name = "journal_entries")
+class JournalEntryEntity {
+
+    @Id
+    @GeneratedValue(strategy = GenerationType.IDENTITY)
+    private Long id;
+
+    @Enumerated(EnumType.STRING)
+    @Column(name = "entry_type", nullable = false, updatable = false, length = 20)
+    private EntryType entryType;
+
+    @Column(name = "posted_at", nullable = false, updatable = false)
+    private Instant postedAt;
+
+    // PERSIST 만 건다. ALL 에 들어 있는 REMOVE 는 전표를 지울 때 줄까지 지운다(원장은 지우지 않는다)
+    @OneToMany(mappedBy = "journalEntry", cascade = CascadeType.PERSIST)
+    private List<JournalLineEntity> lines = new ArrayList<>();
+
+    protected JournalEntryEntity() {}
+
+    // 고객이 맡긴 돈은 은행이 돌려줘야 할 부채라 대변 고객예금, 들어온 현금은 자산이라 차변
+    static JournalEntryEntity deposit(long accountId, BigDecimal amount, Instant postedAt) {
+        if (amount == null) {
+            throw new IllegalArgumentException("amount must not be null");
+        }
+        if (postedAt == null) {
+            throw new IllegalArgumentException("postedAt must not be null");
+        }
+        JournalEntryEntity entry = new JournalEntryEntity();
+        entry.entryType = EntryType.DEPOSIT;
+        entry.postedAt = postedAt.truncatedTo(ChronoUnit.MICROS); // 이유는 AccountEntity.open 과 같다
+        entry.lines.add(new JournalLineEntity(entry, LedgerAccount.CASH, null, Side.DEBIT, amount));
+        entry.lines.add(new JournalLineEntity(entry, LedgerAccount.CUSTOMER_DEPOSIT, accountId, Side.CREDIT, amount));
+        return entry;
+    }
+
+    Long getId() {
+        return id;
+    }
+
+    EntryType getEntryType() {
+        return entryType;
+    }
+
+    Instant getPostedAt() {
+        return postedAt;
+    }
+
+    List<JournalLineEntity> getLines() {
+        return List.copyOf(lines);
+    }
+
+    // 값을 추가하면 V3 의 ck_journal_entries_entry_type 도 새 마이그레이션으로 함께 바꾼다
+    enum EntryType {
+        DEPOSIT
+    }
+}
```

**왜:** 입금 전표 하나를 객체 하나로 만든다. `deposit()`이 "차변 현금 / 대변 고객예금" 두 줄을 함께 만들어서, 한 줄만 있는 입금 전표가 생길 수 없다. 원장은 추가만 하므로 만든 뒤 바꾸는 메서드가 없고, 모든 컬럼이 `updatable = false`다. 줄 저장은 `cascade = PERSIST`로 전표를 저장할 때 함께 한다. `ALL`을 쓰지 않은 이유는 `REMOVE`가 들어 있어서다. 줄 목록은 복사본(`List.copyOf`)으로만 내보낸다.

## 2. `src/main/java/com/pocketbank/account/domain/JournalLineEntity.java` (새 파일)

```diff
+package com.pocketbank.account.domain;
+
+import jakarta.persistence.Column;
+import jakarta.persistence.Entity;
+import jakarta.persistence.EnumType;
+import jakarta.persistence.Enumerated;
+import jakarta.persistence.FetchType;
+import jakarta.persistence.GeneratedValue;
+import jakarta.persistence.GenerationType;
+import jakarta.persistence.Id;
+import jakarta.persistence.JoinColumn;
+import jakarta.persistence.ManyToOne;
+import jakarta.persistence.Table;
+import java.math.BigDecimal;
+
+// 전표(JournalEntryEntity)를 통해서만 만든다. 줄 하나만 따로 저장하는 길을 열지 않는다
+@Entity
+@Table(name = "journal_lines")
+class JournalLineEntity {
+
+    @Id
+    @GeneratedValue(strategy = GenerationType.IDENTITY)
+    private Long id;
+
+    @ManyToOne(fetch = FetchType.LAZY, optional = false)
+    @JoinColumn(name = "journal_entry_id", nullable = false, updatable = false)
+    private JournalEntryEntity journalEntry;
+
+    @Enumerated(EnumType.STRING)
+    @Column(name = "ledger_account", nullable = false, updatable = false, length = 30)
+    private LedgerAccount ledgerAccount;
+
+    // 계좌 객체가 아니라 ID 만 둔다. 줄을 읽을 때 계좌까지 읽을 일이 없고, 원장이 계좌 엔티티 구조에 묶이지 않는다
+    @Column(name = "account_id", updatable = false)
+    private Long accountId;
+
+    @Enumerated(EnumType.STRING)
+    @Column(name = "side", nullable = false, updatable = false, length = 6)
+    private Side side;
+
+    @Column(name = "amount", nullable = false, updatable = false, precision = 19, scale = 0)
+    private BigDecimal amount;
+
+    protected JournalLineEntity() {}
+
+    JournalLineEntity(
+            JournalEntryEntity journalEntry,
+            LedgerAccount ledgerAccount,
+            Long accountId,
+            Side side,
+            BigDecimal amount) {
+        this.journalEntry = journalEntry;
+        this.ledgerAccount = ledgerAccount;
+        this.accountId = accountId;
+        this.side = side;
+        this.amount = amount;
+    }
+
+    JournalEntryEntity getJournalEntry() {
+        return journalEntry;
+    }
+
+    LedgerAccount getLedgerAccount() {
+        return ledgerAccount;
+    }
+
+    Long getAccountId() {
+        return accountId;
+    }
+
+    Side getSide() {
+        return side;
+    }
+
+    BigDecimal getAmount() {
+        return amount;
+    }
+
+    // 레슨 3a 에서 계정과목 테이블로 옮긴다. 그 전까지 값을 추가하면 V3 의 CHECK 도 새 마이그레이션으로 바꾼다
+    enum LedgerAccount {
+        CASH,
+        CUSTOMER_DEPOSIT
+    }
+
+    enum Side {
+        DEBIT,
+        CREDIT
+    }
+}
```

**왜:** 분개 줄 하나. 전표와의 연결(`journal_entry_id`)은 줄 쪽이 외래 키를 가지므로 `@ManyToOne`으로 두고 `LAZY`로 읽는다. 계좌는 `@ManyToOne`이 아니라 `Long accountId`로 뒀다. 줄을 읽을 때 계좌까지 읽을 일이 없고, 무결성은 DB 외래 키가 지킨다. 계정과목·차대 구분은 3a 전까지 enum으로 두고, 값을 더할 때는 V3의 CHECK도 새 마이그레이션으로 바꿔야 한다.

## 3. `ROADMAP.md`

```diff
@@ -4,3 +4,3 @@
 
-- **현재 위치:** 2번 계좌 개설 완료. `POST /api/accounts`로 계좌를 개설한다(채널계 컨트롤러 → 계정계 정문 `AccountApi` → 서비스 → DB). 3번 입금 + 원장 진행 중(원장 설계 정책 결정, ① 원장 테이블 완료).
+- **현재 위치:** 2번 계좌 개설 완료. `POST /api/accounts`로 계좌를 개설한다(채널계 컨트롤러 → 계정계 정문 `AccountApi` → 서비스 → DB). 3번 입금 + 원장 진행 중(원장 설계 정책 결정, ① 원장 테이블, ②-a 원장 엔티티 완료).
 - **목표:** REST API를 만드는 연습이 아니라, 실제 금융 IT 시스템의 구조와 거래 처리 방식을 시뮬레이션하며 배운다. 계정계·채널계·대외계에 더해 복식부기 원장, 금융 전문통신, FEP, 가상 공동망, 영업일·마감, 대사·청산까지 다룬다. 기술을 쓰는 것 자체가 목적이 아니라, **그 기술이 왜 필요한지를 장애와 실패로 먼저 겪는 것**이 목적이다.
@@ -142,3 +142,4 @@ MSA와 Kafka는 **문제를 직접 재현한 뒤에** 도입한다. 처음부터
   - ✅ ① 원장 테이블 (`V3__create_journal.sql`: 전표 헤더 `journal_entries` + 분개 줄 `journal_lines`)
-  - ⬜ ② 원장 엔티티와 저장소
+  - ✅ ②-a 원장 엔티티 (`JournalEntryEntity`, `JournalLineEntity`)
+  - ⬜ ②-b 원장 저장소와 저장 테스트
   - ⬜ ③ 입금 서비스 (재현: 원장 저장 실패 시 잔액만 늘어남, 소수·0 이하·범위 초과 금액)
```

**왜:** ②를 ②-a(엔티티)와 ②-b(저장소)로 나눴다. 한 묶음에 코드 파일 2~3개 규칙 때문이다.

---

## 테스트 변경 (코드는 생략)

| 파일 | 바꾼 것 | 왜 |
|---|---|---|
| `JournalEntryEntityTest.java` (새 파일) | 입금 전표 두 줄의 계정과목·차대·계좌·금액, 줄이 자기 전표를 가리킴, 시각 마이크로초 자름, 줄 목록 수정 불가, 금액·시각 null 거부. 5개 | 차대가 뒤바뀌거나 계좌가 엉뚱한 줄에 붙거나 역참조가 빠지면 실패한다 |

## 재현 → 통과

- 테스트 먼저 작성: 엔티티가 없어 컴파일 실패 → 엔티티 추가 후 5개 통과
- 스키마 검증이 새 엔티티도 보는지 확인: 컬럼 이름을 `ledger_acount`로 일부러 틀리자 `AccountRepositoryTest`가 `missing column [ledger_acount] in table [journal_lines]`로 실패. 되돌린 뒤 통과

## 서브 에이전트 검증

규칙(protected 생성자, setter 없음, STRING enum, LAZY, equals/hashCode 없음, 불변 목록, 마이크로초), V3 매핑(이름·길이·NULL 여부·자릿수), 주석 규칙, 테스트가 이름대로 증명하는지 모두 문제없다고 확인됐다.

| # | 지적 | 반영 |
|---|---|---|
| 1 | `@OneToMany`에 `@OrderBy("id")`가 없어 DB에서 다시 읽은 줄 순서가 보장되지 않는다 | ②-b에서 다시 읽는 테스트와 함께 넣는다 |
| 2 | `List.copyOf(lines)`는 지연 로딩 목록을 읽는다. `open-in-view: false`라 트랜잭션 밖에서 부르면 `LazyInitializationException` | ②-b·③에서 트랜잭션 안에서 결과 객체로 바꾸게 한다 |
| 3 | 줄 생성자가 package-private라 같은 패키지에서 줄을 따로 만들 수 있다 | 변경 없음. 줄 저장소를 만들지 않아 따로 저장할 길이 없다 |
| 4 | null 검사 두 경우를 한 테스트에 묶었다 | 변경 없음. 각각 빼 보면 둘 다 실패한다고 확인됨 |

## 바뀐 파일

```
 M ROADMAP.md
?? docs/changes/03-deposit-2a.md
?? src/main/java/com/pocketbank/account/domain/JournalEntryEntity.java
?? src/main/java/com/pocketbank/account/domain/JournalLineEntity.java
?? src/test/java/com/pocketbank/account/domain/JournalEntryEntityTest.java
 M docs/changes/03-deposit.md
```

## 남은 작업

- ②-b 원장 저장소, 실제 DB에 저장·다시 읽기 테스트, `@OrderBy("id")`
- ③ 입금 서비스. 커밋하는 테스트의 정리 순서(줄 → 전표 → 계좌)
