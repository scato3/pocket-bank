# 레슨 8a · ⑤-a 밖에 내보내는 거래번호 (V12 public_id)

- 범위: 전표에 공개용 거래번호 `public_id`(UUID)를 더하고 엔티티가 만든다. 취소 조회·내역에 싣기는 ⑤-b, HTTP는 ⑤-c
- 상태: 커밋 전
- 사용자 결정: 거래번호는 전표에 따로 저장하는 무작위 UUID(내부 id 그대로·커서처럼 암호화 대신)
- 파일: 마이그레이션 1개(새 V12), 운영 1개(`JournalEntryEntity`), 테스트 2개

---

## 설계 선택

1. **문제:** 고객이 "10:00 입금 1,000원"을 취소하려면 그 거래를 가리킬 번호가 필요하다. 내역 항목에는 지금 식별자가 없다. 전표 내부 id는 은행 전체에서 늘어나는 번호라 그대로 내보내면 번호 차이로 거래량이 드러난다(레슨 7에서 커서를 암호화한 이유).
2. **추천(구현, 사용자 결정): 전표에 무작위 UUID 컬럼.**
   - 거래번호는 영수증·문의에 오래 남는 값이다. 커서처럼 암호화하면 키를 바꿀 때 예전 번호가 모두 무효가 되고, 조회할 때마다 모양이 달라져(nonce) 고정된 번호가 되지 못한다.
   - 엔티티가 `UUID.randomUUID()`로 만든다. 저장 전에도 값이 있고 저장 뒤 다시 읽을 필요가 없다. DB 기본값(`gen_random_uuid()`)은 기존 행을 채우고 SQL로 바로 넣는 전표용으로 남긴다.
   - **확인한 사실:** Java에서 만들기를 빼면 Hibernate가 `null`을 그대로 넣어 DB 기본값이 쓰이지 않고 NOT NULL로 실패한다. 기본값이 실수를 조용히 덮지 않는다.
3. **다른 방식**

| 방식 | 판단 |
|---|---|
| 내부 id 그대로 | 가장 단순하지만 거래량이 드러난다. 사용자가 고르지 않음 |
| 커서처럼 AES-GCM으로 감싸기 | 마이그레이션이 없지만 키 교체 때 무효, 조회마다 다른 모양 |
| UUID v7(PostgreSQL 18 `uuidv7()`) | 시각 순서라 색인 삽입이 몰려 유리하지만 앞 48비트가 밀리초 시각이라 번호만으로 거래 시각·순서가 드러난다 |
| DB가 만들고 Hibernate `@Generated`로 읽어 오기 | 생성 위치가 DB 한 곳이지만 저장 전에는 값이 없다 |
| `@NaturalId`, `publicId` 기준 `equals` | Hibernate 자연 키 조회·캐시를 쓸 수 있다. 지금은 Spring Data `findByPublicId`로 충분하고 엔티티를 Set에 담는 코드가 없다(서브 에이전트 ALTERNATIVE) |

4. **마이그레이션과 append-only 트리거:** 휘발성 기본값으로 `ADD COLUMN`을 하면 PostgreSQL이 테이블을 다시 쓰며 행마다 값을 계산한다. 이건 UPDATE가 아니라 V10 트리거가 돌지 않는다(돌았다면 마이그레이션이 append-only 오류로 실패했을 것이다). 흔히 쓰는 "nullable 컬럼 추가 → 배치 UPDATE로 채우기"는 이 테이블에서는 트리거에 막혀, 기본값으로 채우는 방식이 트리거를 끄지 않는 길이다.
   - **운영이라면:** 재작성 동안 ACCESS EXCLUSIVE 락을 잡는다. `lock_timeout`을 걸고, 유니크 인덱스는 트랜잭션 없는 별도 마이그레이션에서 `CREATE UNIQUE INDEX CONCURRENTLY` 뒤 `ADD CONSTRAINT … UNIQUE USING INDEX`로 붙인다.
5. **권한:** V11의 테이블 단위 `GRANT SELECT, INSERT`는 나중에 더한 컬럼에도 적용된다. UPDATE는 `status`만이라 `public_id`는 앱이 바꿀 수 없다(`updatable = false`, 컬럼 권한, 트리거 세 겹).

```sql
-- 밖에 내보내는 거래번호(레슨 8a ⑤ 사용자 결정). 내부 id 는 은행 전체에서 늘어나는 번호라 그대로 내보내면 거래량이 드러난다
-- 커서처럼 암호화하지 않고 따로 저장하는 무작위 값으로 둔다. 거래번호는 영수증·문의에 오래 남는데, 암호화하면 키를 바꿀 때
-- 예전 번호가 모두 무효가 되고 조회할 때마다 모양이 달라진다
-- 기본값은 기존 행을 채우고, SQL 로 바로 넣는 전표(운영 수작업·테스트)도 번호를 받게 남긴다. 앱은 Java 에서 만들어 넣는다
-- 컬럼을 더하며 기존 행을 채우는 건 UPDATE 가 아니라 append-only 트리거(V10)가 돌지 않는다. 앱 계정 권한(V11)은 테이블 단위라
-- 새 컬럼의 SELECT·INSERT 도 된다
ALTER TABLE journal_entries
    ADD COLUMN public_id UUID NOT NULL DEFAULT gen_random_uuid();
ALTER TABLE journal_entries
    ADD CONSTRAINT uq_journal_entries_public_id UNIQUE (public_id);
```

```diff
diff --git a/hyunsu/src/main/java/com/pocketbank/account/domain/JournalEntryEntity.java b/hyunsu/src/main/java/com/pocketbank/account/domain/JournalEntryEntity.java
index db550ad..25ca456 100644
--- a/hyunsu/src/main/java/com/pocketbank/account/domain/JournalEntryEntity.java
+++ b/hyunsu/src/main/java/com/pocketbank/account/domain/JournalEntryEntity.java
@@ -20,6 +20,7 @@ import java.time.Instant;
 import java.time.temporal.ChronoUnit;
 import java.util.ArrayList;
 import java.util.List;
+import java.util.UUID;
 
 // 원장은 추가만 한다. 만든 뒤 바꾸는 것은 취소 표시(status) 하나뿐이고, 취소는 차대를 뒤집은 새 전표(역분개)로 남긴다
 @Entity
@@ -30,6 +31,13 @@ class JournalEntryEntity {
     @GeneratedValue(strategy = GenerationType.IDENTITY)
     private Long id;
 
+    // 밖에 내보내는 거래번호(V12). 앱이 저장하는 전표는 여기서 만든 값만 쓰인다. 저장 전에도 값이 있고 저장 뒤 다시 읽지 않아도 된다
+    // DB 기본값은 V12 이전 행과 SQL 로 바로 넣는 전표용이다
+    // 빠뜨리면 Hibernate 가 null 을 그대로 넣어 DB 기본값이 쓰이지 않고, 전표를 저장하는 테스트가 모두 NOT NULL 로 실패한다(확인함)
+    // 무작위(v4)다. 시각이 담긴 v7 은 색인에 유리하지만 번호만으로 거래 시각이 드러난다
+    @Column(name = "public_id", nullable = false, updatable = false)
+    private UUID publicId;
+
     @Enumerated(EnumType.STRING)
     @Column(name = "entry_type", nullable = false, updatable = false, length = 20)
     private EntryType entryType;
@@ -110,6 +118,7 @@ class JournalEntryEntity {
         entry.entryType = entryType;
         entry.postedAt = postedAt.truncatedTo(ChronoUnit.MICROS); // 이유는 AccountEntity.open 과 같다
         entry.status = Status.POSTED;
+        entry.publicId = UUID.randomUUID();
         for (Line line : lines) {
             entry.lines.add(
                     new JournalLineEntity(entry, line.ledgerAccount(), line.accountId(), line.side(), line.amount()));
@@ -183,6 +192,10 @@ class JournalEntryEntity {
         return postedAt;
     }
 
+    UUID getPublicId() {
+        return publicId;
+    }
+
     Status getStatus() {
         return status;
     }
```

## 테스트 변경

| 파일 | 변경 |
|---|---|
| `JournalEntryEntityTest` | 전표마다(역분개 포함) 거래번호가 있고 서로 다르다 |
| `JournalEntryRepositoryTest` | 저장 후 다시 읽어도 같은 번호, SQL로 넣은 전표도 번호를 받는다(DB 기본값) / 원전표를 취소해도 번호가 그대로다 |

## 검증

- **재현 → 수정:** 테스트를 먼저 써 컴파일 실패(`getPublicId` 없음) → V12 + 엔티티 → 통과
- **변이:** 엔티티에서 번호 만들기를 빼면 전표를 저장하는 테스트 5개가 `null value in column "public_id"`로 실패, 엔티티 테스트는 NPE → 되돌림
- **`./gradlew check --rerun-tasks`:** 종료 코드 0, 테스트 337개 통과

| 구분 | 내용 | 처리 |
|---|---|---|
| MUST FIX | 없음 | — |
| SHOULD IMPROVE | 엔티티 주석의 "(확인: 저장소 테스트)"가 어느 테스트인지 모호(그 동작만 고정한 테스트는 없다) | "전표를 저장하는 테스트가 모두 NOT NULL로 실패한다(확인함)"로 |
| SHOULD IMPROVE | 엔티티 테스트 주석이 V12 주석과 같은 설명 | 지움 |
| SHOULD IMPROVE | 원전표를 취소한 뒤 번호가 그대로인지 확인 없음 | 저장소 테스트에 단언 추가 |
| ALTERNATIVE | `@NaturalId`·`equals`, 운영 마이그레이션 절차 | 위 |
| DEFER | 무작위 UUID 유니크 인덱스의 페이지 분할 비용(성능 실험 안 함) / ⑤-b에서 내역의 거래번호와 커서 이름이 헷갈리지 않게 | 이후 |
| KEEP | DB 기본값 유지, v4 선택, `updatable = false`, SQL 표기 | — |
| KEEP (사용자 질문) | 번호를 만드는 곳이 둘(DB 기본값, 엔티티) | 한 행에 두 번이 아니라 경로마다 하나다: 앱(JPA) 저장은 엔티티 값만 쓰이고(Hibernate가 값을 직접 넣는다), V12 이전 행과 SQL 직접 삽입은 DB 기본값. 한 곳으로 모으는 방법(기본값을 채운 뒤 `DROP DEFAULT`, DB만 + `@Generated`, `@UuidGenerator`)은 SQL 삽입 테스트 수정이나 저장 전 값 없음을 감수해야 해 지금 구조를 두고 주석으로 역할을 밝혔다 |

## 바뀐 파일

```
 M src/main/java/com/pocketbank/account/domain/JournalEntryEntity.java
 M src/test/java/com/pocketbank/account/domain/JournalEntryEntityTest.java
 M src/test/java/com/pocketbank/account/domain/JournalEntryRepositoryTest.java
?? src/main/resources/db/migration/V12__journal_entry_public_id.sql
 M ROADMAP.md
 M docs/changes/08a-reversal.md
?? docs/changes/08a-reversal-8.md
```

## 남은 작업

⑤-b 취소를 거래번호로 찾기(`findForUpdateByPublicId`)와 거래 내역 항목에 거래번호 싣기 → ⑤-c `POST /api/accounts/{계좌번호}/transactions/{거래번호}/cancel`
