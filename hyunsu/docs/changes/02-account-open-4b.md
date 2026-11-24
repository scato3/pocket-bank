# 레슨 2 · ④-b 계정계 정문 `AccountApi`

- 목표: 다른 모듈(⑤의 채널계 컨트롤러)이 계정계에 계좌 개설을 시킬 수 있는 공개 입구를 만든다
- 검증: `./gradlew check --rerun-tasks` 종료 코드 0, 테스트 31개 통과. 서브 에이전트 검증 반영
- 상태: 커밋 전 (작업 트리 diff)

---

## 1. `src/main/java/com/pocketbank/account/AccountApi.java` (새 파일)

```diff
+++ b/src/main/java/com/pocketbank/account/AccountApi.java
@@ -0,0 +1,21 @@
+package com.pocketbank.account;
+
+import com.pocketbank.account.domain.AccountService;
+import org.springframework.stereotype.Component;
+
+// 계정계의 정문
+// 트랜잭션 경계는 서비스 메서드가 갖고 여기서는 전달만 한다. 여기에 클래스 단위 readOnly 를 걸면
+// open 이 읽기 전용 트랜잭션에 합류해 nextval 이 실패한다 (AccountApiTest 가 확인)
+@Component
+public class AccountApi {
+
+    private final AccountService accountService;
+
+    AccountApi(AccountService accountService) {
+        this.accountService = accountService;
+    }
+
+    public AccountResult open(String ownerName) {
+        return accountService.open(ownerName);
+    }
+}
```

**왜:** 채널계가 계정계 내부(`domain`)의 `AccountService`를 직접 쓰면 경계 테스트가 막는다(아래 재현). 계정계 루트 패키지에 정문을 두고, 다른 모듈은 이것만 쓴다. 나중에 계정계 안에서 서비스를 입금·출금·이체로 나눠도 다른 모듈은 이 메서드 시그니처만 보므로 바뀌지 않는다.

정한 것:
- 트랜잭션은 정문에서 열지 않는다. 클래스에 `readOnly` 트랜잭션을 걸면 쓰기 메서드가 그 안에 합류해 실패한다(④-a 검증에서 짚은 위험)
- 입력 객체(`OpenAccountCmd`)는 아직 만들지 않는다. 입력이 하나뿐이라 감싸도 얻는 게 없다. 입력이 여러 개가 되는 레슨 3부터 `...Cmd`를 쓴다
- 지금은 채널계 컨트롤러가 정문을 바로 부른다. 채널계 서비스는 할 일(멱등키)이 생기는 9번에서 만든다

## 2. `src/main/java/com/pocketbank/account/domain/AccountService.java`

```diff
@@ -7,5 +7,5 @@ import org.springframework.stereotype.Service;
 import org.springframework.transaction.annotation.Transactional;
 
-// 다음 단계에서 계정계 루트의 공개 API(AccountApi)가 부르려고 public 으로 둔다
+// 계정계 루트의 정문(AccountApi)이 부르려고 public 으로 둔다
 @Service
 public class AccountService {
```

**왜:** 이제 `AccountApi`가 있으니 "다음 단계에서"라는 말을 지웠다.

## 3. `src/main/java/com/pocketbank/account/package-info.java`

```diff
@@ -3,5 +3,6 @@
  *
  * <ul>
- *   <li>이 패키지 바로 아래(루트)의 public 타입만 다른 모듈에 공개된다 (예: AccountResult, AccountStatus)
+ *   <li>이 패키지 바로 아래(루트)의 public 타입만 다른 모듈에 공개된다 (AccountApi, AccountResult, AccountStatus)
+ *   <li>다른 모듈은 계정계에 일을 시킬 때 정문인 AccountApi 만 쓴다
  *   <li>하위 패키지(domain 등)는 모듈 내부. 다른 모듈이 직접 쓰면 ModularityTest 가 실패한다
  *   <li>다른 모듈(channel · external)에 의존하지 않는다. 계정계는 누가 부르는지 몰라야 한다
```

**왜:** "다른 모듈은 정문만 쓴다"는 규칙을 여러 파일에 반복하지 않고 모듈 설명(이 파일) 한 곳에 둔다. 공개 타입 목록에 `AccountApi`를 넣었다.

---

## 테스트 변경 (코드는 생략)

| 파일 | 바꾼 것 | 왜 |
|---|---|---|
| `AccountApiTest.java` (새 파일) | 정문으로 개설해 결과 객체를 받고, 다른 세션에서 실제로 저장됐는지 센다. 테스트가 감싸는 트랜잭션을 끄고(운영처럼 서비스가 커밋), 끝나면 커밋된 행을 지운다 | 정문 연결과 정문의 트랜잭션 설정 실수를 잡는다(아래 실험). 공유 컨테이너 규칙상 커밋한 데이터는 직접 지운다 |

## 재현 → 통과

- 채널계에 임시 클래스를 넣어 `domain`의 `AccountService`를 직접 주입받게 했더니 `ModularityTest` 실패: `Module 'channel' depends on non-exposed type com.pocketbank.account.domain.AccountService within module 'account'!`
- 같은 임시 클래스가 `AccountApi`를 쓰게 바꾸자 통과
- 임시 클래스는 삭제했다. 실제 사용처(채널계 컨트롤러)는 ⑤에서 만든다

## 서브 에이전트 검증

- 정문 위치·이름, 같은 모듈 안 의존, package-private 생성자, 정문에 트랜잭션을 두지 않은 것, 임시 클래스 삭제, 테스트 정리 방식은 맞다고 확인
- 실험으로 확인: `AccountApi`에 `@Transactional(readOnly = true)`를 걸면 이 테스트가 `cannot execute nextval() in a read-only transaction`으로 실패한다. 이 사실을 테스트 주석에 남겼다. 확인 후 원래대로 되돌렸다
- 고친 것: 주석 중복("다른 모듈은 정문만 쓴다")을 `package-info` 한 곳으로, 정문 주석의 개념 설명 삭제와 트랜잭션 이유를 "경계는 서비스 메서드가 갖는다"로 정확하게, 테스트에 커밋 여부 확인(`COUNT(*)`) 추가

## 바뀐 파일 (이번 묶음)

```
 M src/main/java/com/pocketbank/account/domain/AccountService.java
 M src/main/java/com/pocketbank/account/package-info.java
?? src/main/java/com/pocketbank/account/AccountApi.java
?? src/test/java/com/pocketbank/account/AccountApiTest.java
?? docs/changes/02-account-open-4b.md
(테스트 주석 정리 묶음의 파일 8개와 02-comment-cleanup-2.md 도 아직 커밋 전)
```

## 남은 작업

- ⑤ 채널계 HTTP API `POST /api/accounts` (요청 검증으로 잘못된 입력은 400)
