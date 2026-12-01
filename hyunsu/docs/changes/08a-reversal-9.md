# 레슨 8a · ⑤-b1 취소를 거래번호로 찾기

- 범위: `AccountService.cancel`이 내부 전표 id 대신 고객이 가진 거래번호(`public_id`, ⑤-a)를 받는다. 원전표 잠금 조회도 거래번호로. 내역에 거래번호 싣기는 ⑤-b2, HTTP는 ⑤-c
- 상태: 커밋 전
- 파일: 운영 2개(`JournalEntryRepository`, `AccountService`), 테스트 3개(`AccountCancelTest`·`AccountConcurrencyTest` 도우미를 거래번호로, `JournalEntryRepositoryTest` 허용 목록). 테스트 변경은 도우미와 인자 타입을 바꾼 기계적 변경이다

---

## 무엇이 바뀌나

- 고객은 내부 id를 모른다(⑤-a). 취소 요청이 가져오는 건 거래번호(UUID)뿐이라, 원전표를 그 번호로 찾아 잠근다: `@Lock(PESSIMISTIC_WRITE) findForUpdateByPublicId(UUID)`.
- `public_id`는 UNIQUE라 많아야 한 행만 잠기고, UNIQUE 제약이 만든 인덱스로 찾는다(EXPLAIN은 확인 안 함).
- 잠금 순서(원전표 → 계좌번호 순 계좌)와 검사 순서는 ④-a 그대로다. 매개변수 이름은 내부 id와 헷갈리지 않게 `transactionNumber`.

```diff
diff --git a/hyunsu/src/main/java/com/pocketbank/account/domain/AccountService.java b/hyunsu/src/main/java/com/pocketbank/account/domain/AccountService.java
index 62bcb35..b6effb9 100644
--- a/hyunsu/src/main/java/com/pocketbank/account/domain/AccountService.java
+++ b/hyunsu/src/main/java/com/pocketbank/account/domain/AccountService.java
@@ -14,6 +14,7 @@ import java.util.HashMap;
 import java.util.Map;
 import java.util.SortedMap;
 import java.util.TreeMap;
+import java.util.UUID;
 import org.springframework.stereotype.Service;
 import org.springframework.transaction.annotation.Transactional;
 
@@ -105,9 +106,9 @@ public class AccountService {
     // 동시 취소는 원전표 잠금에서 줄을 서고, 뒤 요청은 REVERSED 를 읽어 거부된다. 전표를 잠그는 건 취소뿐이라 다른 거래와
     // 잠금 순서가 엇갈리지 않는다
     @Transactional
-    public AccountResult cancel(String accountNumber, long transactionId) {
+    public AccountResult cancel(String accountNumber, UUID transactionNumber) {
         JournalEntryEntity original = journalEntryRepository
-                .findForUpdateById(transactionId)
+                .findForUpdateByPublicId(transactionNumber)
                 .orElseThrow(() -> new BusinessException(ErrorCode.TRANSACTION_NOT_FOUND));
         SortedMap<String, JournalLineEntity> customerLines = customerLinesByAccountNumber(original);
         JournalLineEntity requesterLine = customerLines.get(accountNumber);
diff --git a/hyunsu/src/main/java/com/pocketbank/account/domain/JournalEntryRepository.java b/hyunsu/src/main/java/com/pocketbank/account/domain/JournalEntryRepository.java
index 6ec7b4c..ebbc480 100644
--- a/hyunsu/src/main/java/com/pocketbank/account/domain/JournalEntryRepository.java
+++ b/hyunsu/src/main/java/com/pocketbank/account/domain/JournalEntryRepository.java
@@ -2,6 +2,7 @@ package com.pocketbank.account.domain;
 
 import jakarta.persistence.LockModeType;
 import java.util.Optional;
+import java.util.UUID;
 import org.springframework.data.jpa.repository.Lock;
 import org.springframework.data.repository.Repository;
 
@@ -13,8 +14,9 @@ interface JournalEntryRepository extends Repository<JournalEntryEntity, Long> {
 
     Optional<JournalEntryEntity> findById(Long id);
 
-    // 취소할 원전표를 잠근다. 같은 거래를 동시에 취소하면 뒤 요청이 여기서 기다렸다가 커밋된 상태(REVERSED)를 읽는다
+    // 취소할 원전표를 고객이 가진 거래번호(public_id)로 찾아 잠근다. 같은 거래를 동시에 취소하면 뒤 요청이 여기서 기다렸다가
+    // 커밋된 상태(REVERSED)를 읽는다
     // 앱 계정은 전표의 status 만 UPDATE 할 수 있는데, 잠금은 이 컬럼 UPDATE 권한으로 된다(확인: AppDbRolePrivilegeTest)
     @Lock(LockModeType.PESSIMISTIC_WRITE)
-    Optional<JournalEntryEntity> findForUpdateById(Long id);
+    Optional<JournalEntryEntity> findForUpdateByPublicId(UUID publicId);
 }
```

## 테스트 변경

| 파일 | 변경 |
|---|---|
| `AccountCancelTest` | 최근 전표의 거래번호를 읽는 도우미(`lastTransactionOf`)로 바꿈. 상태·역분개 줄 조회도 거래번호로. 없는 거래는 `UUID.randomUUID()` |
| `AccountConcurrencyTest` | 같은 도우미로 바꿈 |
| `JournalEntryRepositoryTest` | 원장 저장소 허용 메서드 `findForUpdateById` → `findForUpdateByPublicId` |

## 검증

- **재현 → 수정:** 테스트를 거래번호로 먼저 바꿔 컴파일 실패(`UUID cannot be converted to long`) → 서비스·저장소 변경 → 통과
- **변이:** 새 조회에서 `@Lock`을 빼자 동시 취소 테스트 2개(입금·출금)가 실패 → 되돌림. 새 조회도 잠근다는 걸 동시성 테스트가 지킨다
- **`./gradlew check --rerun-tasks`:** 종료 코드 0, 테스트 337개 통과

| 구분 | 내용 | 처리 |
|---|---|---|
| MUST FIX | 없음 | — |
| SHOULD IMPROVE | 서비스 매개변수 `transactionId`가 내부 id와 헷갈린다 | `transactionNumber` |
| ALTERNATIVE | `@Query("SELECT e … WHERE e.publicId = :publicId")` + `@Lock` | 같은 SQL. 파생 쿼리가 더 간결해 유지 |
| DEFER | 거래번호가 null이면(파생 쿼리가 `IS NULL`로 만드는지는 확인 안 함) | ⑤-c에서 경로 변수를 `UUID`로 받아 형식 오류는 400, null은 들어오지 않게 |
| KEEP | 잠금 구문(Hibernate PostgreSQL은 `FOR NO KEY UPDATE`, 계좌 잠금에서 로그로 확인한 것과 같은 방언), 옛 문서의 `findForUpdateById` 언급은 당시 기록이라 둔다 | — |

## 바뀐 파일

```
 M src/main/java/com/pocketbank/account/domain/AccountService.java
 M src/main/java/com/pocketbank/account/domain/JournalEntryRepository.java
 M src/test/java/com/pocketbank/account/domain/AccountCancelTest.java
 M src/test/java/com/pocketbank/account/domain/AccountConcurrencyTest.java
 M src/test/java/com/pocketbank/account/domain/JournalEntryRepositoryTest.java
 M ROADMAP.md
 M docs/changes/08a-reversal.md
?? docs/changes/08a-reversal-9.md
```

## 남은 작업

⑤-b2 거래 내역 항목에 거래번호(`transactionId`가 아니라 커서와 헷갈리지 않는 이름) → ⑤-c 취소 HTTP API
