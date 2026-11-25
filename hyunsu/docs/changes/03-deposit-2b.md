# 레슨 3 · ②-b 원장 저장소

- 범위: 원장 저장소와 실제 DB 저장·다시 읽기 테스트, 줄 순서 고정. 입금 서비스는 ③
- 검증: `./gradlew check --rerun-tasks` 종료 코드 0, 테스트 57개 통과
- 상태: 커밋 전

---

## 1. `src/main/java/com/pocketbank/account/domain/JournalEntryRepository.java` (새 파일)

```diff
+package com.pocketbank.account.domain;
+
+import java.util.Optional;
+import org.springframework.data.repository.Repository;
+
+// JpaRepository 대신 Repository 를 상속해 필요한 메서드만 연다. JpaRepository 는 delete·deleteAll 을 함께 열어
+// 추가만 하는 원장을 지울 길이 생긴다
+interface JournalEntryRepository extends Repository<JournalEntryEntity, Long> {
+
+    JournalEntryEntity save(JournalEntryEntity entry);
+
+    Optional<JournalEntryEntity> findById(Long id);
+}
```

**왜:** 흔히 쓰는 `JpaRepository`를 상속하면 `delete`, `deleteAll`, `deleteAllInBatch` 같은 메서드가 자동으로 생긴다. 원장은 추가만 해야 하니, 아무것도 없는 `Repository`를 상속하고 필요한 `save`·`findById`만 선언했다. 선언만 해도 Spring Data가 기본 구현(`SimpleJpaRepository`)의 같은 메서드로 연결해 준다.

## 2. `src/main/java/com/pocketbank/account/domain/JournalEntryEntity.java`

```diff
@@ -12,4 +12,5 @@ import jakarta.persistence.GenerationType;
 import jakarta.persistence.Id;
 import jakarta.persistence.OneToMany;
+import jakarta.persistence.OrderBy;
 import jakarta.persistence.Table;
 import java.math.BigDecimal;
@@ -36,5 +37,7 @@ class JournalEntryEntity {
 
     // PERSIST 만 건다. ALL 에 들어 있는 REMOVE 는 전표를 지울 때 줄까지 지운다(원장은 지우지 않는다)
+    // 순서를 정하지 않으면 DB 는 디스크에 놓인 순서로 돌려준다(id 와 다를 수 있다. JournalEntryRepositoryTest 가 확인)
     @OneToMany(mappedBy = "journalEntry", cascade = CascadeType.PERSIST)
+    @OrderBy("id")
     private List<JournalLineEntity> lines = new ArrayList<>();
 
```

**왜:** 순서를 정하지 않고 줄을 읽으면 PostgreSQL은 디스크에 놓인 순서대로 돌려준다. 그 순서가 id 순서와 다를 수 있다는 것을 테스트로 재현했다(아래). 화면·대사 코드가 "첫 줄은 차변" 같은 순서를 믿으면 가끔 틀린다.

## 3. `ROADMAP.md`

```diff
@@ -3,5 +3,5 @@
 ## 현재 위치와 진행 방향
 
-- **현재 위치:** 2번 계좌 개설 완료. `POST /api/accounts`로 계좌를 개설한다(채널계 컨트롤러 → 계정계 정문 `AccountApi` → 서비스 → DB). 3번 입금 + 원장 진행 중(원장 설계 정책 결정, ① 원장 테이블, ②-a 원장 엔티티 완료).
+- **현재 위치:** 2번 계좌 개설 완료. `POST /api/accounts`로 계좌를 개설한다(채널계 컨트롤러 → 계정계 정문 `AccountApi` → 서비스 → DB). 3번 입금 + 원장 진행 중(원장 설계 정책 결정, ① 원장 테이블, ② 원장 엔티티·저장소 완료).
 - **목표:** REST API를 만드는 연습이 아니라, 실제 금융 IT 시스템의 구조와 거래 처리 방식을 시뮬레이션하며 배운다. 계정계·채널계·대외계에 더해 복식부기 원장, 금융 전문통신, FEP, 가상 공동망, 영업일·마감, 대사·청산까지 다룬다. 기술을 쓰는 것 자체가 목적이 아니라, **그 기술이 왜 필요한지를 장애와 실패로 먼저 겪는 것**이 목적이다.
 - **순서:** 돈의 정확성 → 은행 업무 기본(복식부기·취소·보류) → 실패·중복 요청 복구 → 외부 연동(HTTP) → 전문통신·FEP → 가상 공동망 → (문제를 겪고) 서비스 분리 → 이벤트 → 접근 통제와 운영. 각 단계는 바로 앞 단계에서 만든 거래를 재사용한다.
@@ -142,5 +142,5 @@ MSA와 Kafka는 **문제를 직접 재현한 뒤에** 도입한다. 처음부터
   - ✅ ① 원장 테이블 (`V3__create_journal.sql`: 전표 헤더 `journal_entries` + 분개 줄 `journal_lines`)
   - ✅ ②-a 원장 엔티티 (`JournalEntryEntity`, `JournalLineEntity`)
-  - ⬜ ②-b 원장 저장소와 저장 테스트
+  - ✅ ②-b 원장 저장소와 저장 테스트 (`JournalEntryRepository`: 저장·조회만 열고 삭제는 막음)
   - ⬜ ③ 입금 서비스 (재현: 원장 저장 실패 시 잔액만 늘어남, 소수·0 이하·범위 초과 금액)
   - ⬜ ④ 계정계 정문과 채널계 HTTP API
```

**왜:** ② 묶음 완료 표시.

---

## 테스트 변경 (코드는 생략)

| 파일 | 바꾼 것 | 왜 |
|---|---|---|
| `JournalEntryRepositoryTest.java` (새 파일) | 입금 전표를 저장하고 다시 읽으면 종류·시각·두 줄이 그대로 | `cascade = PERSIST`로 줄까지 실제 DB에 들어가는지 확인 |
| 〃 | 다시 읽은 줄은 id 순서 | 디스크 순서를 id와 반대로 만들어 `@OrderBy` 없이는 실패하는 것을 재현 |
| 〃 | 원장 저장소는 저장과 조회만 연다 (허용 목록) | `JpaRepository`로 바꾸거나 `removeById`를 더하면 실패 |

## 재현 → 통과

- 줄 순서: 큰 id 줄을 먼저 넣고 다시 읽자 `[CUSTOMER_DEPOSIT, CASH]`로 실패 → `@OrderBy("id")` 추가 후 통과
- 삭제 메서드: 저장소를 `JpaRepository` 상속으로 바꾸자 실패. 검증 지적으로 허용 목록으로 바꾼 뒤 `removeById`를 더하는 실험에서도 이 테스트만 실패. 둘 다 되돌림

## 서브 에이전트 검증

`Repository` 상속 + 메서드 선언 방식, 직접 넣은 id(9,000,000,001·002)가 공유 DB에 남지 않는 점(롤백), 줄 순서 테스트의 증명력은 문제없다고 확인됐다.

| # | 지적 | 반영 |
|---|---|---|
| 1 | 삭제 메서드 테스트가 이름 앞부분(`delete`/`update`)만 본다. `remove…`는 못 잡는다 | 메서드 이름이 정확히 `save`·`findById`인지 보는 허용 목록으로 바꿈. `removeById` 실험으로 확인 |
| 2 | id가 있는 엔티티를 `save`에 넘기면 `merge`로 간다 | 모든 컬럼이 `updatable = false`라 UPDATE는 나가지 않는다. 레슨 문서에 함정으로 기록 |
| 3 | 테스트 주석 두 곳이 운영 코드 주석과 겹친다 | 테스트 쪽을 줄이거나 바꿈 |
| 4 | 저장·다시 읽기 테스트가 전표 종류를 보지 않는다 | `getEntryType()` 단언 추가 |
| 5 | 줄은 지연 로딩이라 트랜잭션 밖에서 `getLines()`를 부르면 `LazyInitializationException` | ③에서 결과 객체 변환을 서비스 트랜잭션 안에서 한다 |
| 6 | IDENTITY라 전표·줄 INSERT는 `save` 때 바로 나가고, 잔액 UPDATE는 flush 때 나간다 | ③에서 계좌 락을 트랜잭션 첫 조회로 잡는 것(5번 레슨)과 함께 기억 |

## 바뀐 파일

```
 M ROADMAP.md
 M docs/changes/03-deposit.md
 M src/main/java/com/pocketbank/account/domain/JournalEntryEntity.java
?? docs/changes/03-deposit-2b.md
?? src/main/java/com/pocketbank/account/domain/JournalEntryRepository.java
?? src/test/java/com/pocketbank/account/domain/JournalEntryRepositoryTest.java
```

## 남은 작업

- ③ 입금 서비스: 잔액 변경과 원장 저장을 한 트랜잭션에. 재현할 것: 원장 저장 실패 시 잔액만 늘어남, 소수·0 이하·범위 초과 금액. 커밋하는 테스트의 정리 순서(줄 → 전표 → 계좌)
