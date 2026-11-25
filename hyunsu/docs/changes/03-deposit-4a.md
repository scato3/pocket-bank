# 레슨 3 · ④-a 계정계 정문 입금

- 범위: 계정계 정문 `AccountApi.deposit`. 채널계 HTTP 입금 API는 ④-b
- 검증: `./gradlew check --rerun-tasks` 종료 코드 0, 테스트 71개 통과

---

## 1. `src/main/java/com/pocketbank/account/AccountApi.java`

```diff
@@ -1,11 +1,12 @@
 package com.pocketbank.account;
 
 import com.pocketbank.account.domain.AccountService;
+import java.math.BigDecimal;
 import org.springframework.stereotype.Component;
 
 // 계정계의 정문
-// 트랜잭션 경계는 서비스 메서드가 갖고 여기서는 전달만 한다. 여기에 클래스 단위 readOnly 를 걸면
-// open 이 읽기 전용 트랜잭션에 합류해 nextval 이 실패한다 (AccountApiTest 가 확인)
+// 트랜잭션 경계는 서비스 메서드가 갖고 여기서는 전달만 한다. 여기에 readOnly 를 걸면 서비스가 읽기 전용
+// 트랜잭션에 합류해 개설·입금의 쓰기가 실패한다 (AccountApiTest 가 확인)
 @Component
 public class AccountApi {
 
@@ -18,4 +19,8 @@ public class AccountApi {
     public AccountResult open(String ownerName) {
         return accountService.open(ownerName);
     }
+
+    public AccountResult deposit(String accountNumber, BigDecimal amount) {
+        return accountService.deposit(accountNumber, amount);
+    }
 }
```

- 채널계는 계정계 `domain`(서비스·엔티티·저장소)을 볼 수 없다(`ModularityTest`). 정문은 계좌번호·금액을 받고 결과 객체만 돌려준다
- 트랜잭션은 서비스가 연다. 정문에 `readOnly`를 걸면 입금 INSERT가 실패한다. 클래스 주석이 개설만 예로 들고 있어 개설·입금 둘 다로 고쳤다. 오류 문구는 테스트 주석 한 곳에만 둔다

## 2. `ROADMAP.md`, `docs/changes/03-deposit.md`

- ROADMAP: ④를 ④-a(정문, ✅)와 ④-b(HTTP API, ⬜)로 나눴다. 한 묶음 코드 파일 2~3개 규칙 때문이다
- 레슨 정리 문서: 한눈에 보기, 2-6, 재현 → 수정, 면접 Q17 추가

---

## 테스트 변경 (코드는 생략)

| 파일 | 바꾼 것 | 왜 |
|---|---|---|
| `AccountApiTest.java` | 테스트 트랜잭션 밖에서 정문으로 1234원 입금 → 결과 잔액 1234, 다른 연결에서 읽은 잔액 1234, 원장 고객예금 줄 1개 | 정문 연결과 실제 커밋 확인. 1000 같은 흔한 값 대신 1234를 써서 금액을 하드코딩한 구현도 잡는다 |
| `AccountApiTest.java` | 정리를 `deleteCommitted(계좌번호)`로 모음: 줄 → 전표 → 계좌 순서, 트랜잭션 안, 지운 뒤 0건 확인 | 입금 테스트가 원장을 커밋하므로 계좌만 지우면 외래 키 위반 |
| `AccountApiTest.java` | 머리 주석에 입금의 `readOnly` 실패 문구 추가 | 아래 뮤테이션 확인 결과 |

## 재현 → 통과

- 테스트 먼저 작성: 정문에 `deposit`이 없어 컴파일 실패 → 위임 메서드 추가 후 통과
- 뮤테이션: 정문 클래스에 `readOnly`를 걸면 개설 단계(`nextval`)에서 먼저 실패해 입금을 따로 확인할 수 없었다. `deposit` 메서드에만 걸자 `cannot execute INSERT in a read-only transaction`. 되돌림

## 서브 에이전트 검증

정문 시그니처에 `domain` 타입이 없다는 점, 다른 빈을 부르므로 자기 호출이 아니라는 점, 로그·예외에 계좌번호가 없다는 점, open으로 잘못 위임하거나 아무것도 안 하면 테스트가 실패한다는 점이 확인됐다. must-fix는 없었다.

| # | 지적 | 반영 |
|---|---|---|
| 1 | should-fix: `readOnly` 설명이 `AccountApi` 주석과 테스트 머리 주석 두 곳에 있다 | `AccountApi` 주석은 "쓰기가 실패한다 (AccountApiTest 가 확인)"로 줄이고 오류 문구는 테스트에만 둠 |
| 2 | nit: 금액 1000 하나로는 금액을 하드코딩한 구현을 못 잡는다 | 1234로 바꿈 |
| 3 | 정리 헬퍼가 `AccountServiceTest`와 두 벌. 세 번째 사용처(④-b 컨트롤러 테스트)가 생기면 공용 헬퍼로 | ④-b에서 함께 처리 |
| 4 | nit: `finally` 안의 0건 단언이 실패하면 본문의 원래 실패를 가린다. 이체가 생기면 전표 단위 삭제가 상대 계좌 줄까지 지운다 | 변경 없음. 공용 헬퍼를 만들 때 함께 본다 |

## 바뀐 파일

```
 M ROADMAP.md
 M docs/changes/03-deposit.md
 M src/main/java/com/pocketbank/account/AccountApi.java
 M src/test/java/com/pocketbank/account/AccountApiTest.java
?? docs/changes/03-deposit-4a.md
```

## 남은 작업

- ④-b 채널계 HTTP 입금 API. 정리 헬퍼를 테스트 공용으로 빼고, 컨트롤러 테스트는 자기가 만든 계좌만 지운다
