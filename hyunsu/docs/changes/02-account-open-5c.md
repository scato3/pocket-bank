# 레슨 2 · ⑤-c 엔티티 거부를 400으로 (레슨 2 완료)

- 계기: ⑤-b 이후에도 엔티티가 거부한 입력(NUL, NBSP만 있는 이름 등)이 HTTP에서는 500으로 나갔다
- 결정(사용자): 규칙은 엔티티 한 곳에 두고, 컨트롤러 안에서 임시로 400으로 바꾼다. 레슨 4에서 업무 오류 전용 예외로 교체
- 검증: `./gradlew check --rerun-tasks` 종료 코드 0, 테스트 39개 통과. 서브 에이전트 지적 8건 반영(아래)
- 상태: 커밋 전. 이 묶음으로 레슨 2를 마쳤다(ROADMAP ✅, 레슨 정리 문서 `02-account-open.md` 완성)

---

## 1. `src/main/java/com/pocketbank/channel/api/AccountController.java`

```diff
@@ -8,7 +8,11 @@ import jakarta.validation.constraints.NotBlank;
 import jakarta.validation.constraints.Size;
 import java.math.BigDecimal;
 import java.time.Instant;
+import org.slf4j.Logger;
+import org.slf4j.LoggerFactory;
 import org.springframework.http.HttpStatus;
+import org.springframework.http.ProblemDetail;
+import org.springframework.web.bind.annotation.ExceptionHandler;
 import org.springframework.web.bind.annotation.PostMapping;
 import org.springframework.web.bind.annotation.RequestBody;
 import org.springframework.web.bind.annotation.RequestMapping;
@@ -19,6 +23,8 @@ import org.springframework.web.bind.annotation.RestController;
 @RequestMapping("/api/accounts")
 class AccountController {
 
+    private static final Logger log = LoggerFactory.getLogger(AccountController.class);
+
     private final AccountApi accountApi;
 
     AccountController(AccountApi accountApi) {
@@ -31,6 +37,16 @@ class AccountController {
         return AccountResponse.from(accountApi.open(request.ownerName()));
     }
 
+    // 계정계 엔티티가 거부한 입력(숨은 문자 등)을 500 대신 400 으로 돌려준다
+    // 임시 처리(레슨 4 에서 업무 오류 전용 예외로 바꾼다). 한계: 코드 버그로 나는 IllegalArgumentException
+    // (예: 시퀀스 상한과 MAX_SEQUENCE 불일치)도 400 으로 보인다. 그래서 응답과 별개로 로그를 남긴다
+    // 예외 메시지에는 입력값이 들어가지 않는다. 응답에는 고정 문구만 쓴다
+    @ExceptionHandler(IllegalArgumentException.class)
+    ProblemDetail handleInvalidInput(IllegalArgumentException e) {
+        log.warn("account open rejected: {}", e.getMessage());
+        return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, "Invalid account request.");
+    }
+
     record OpenAccountRequest(@NotBlank @Size(max = 50) String ownerName) {}
 
     // 계정계 결과를 그대로 내보내지 않고 API 전용 형식으로 옮긴다. 계정계 결과가 바뀌어도 API 응답은 따로 관리한다
```

**왜:** 요청 검증(`@NotBlank`·`@Size`)은 통과하지만 엔티티가 거부하는 값이 있다. 그 예외(`IllegalArgumentException`)를 처리하지 않으면 사용자 입력 실수가 500으로 보인다. 처리기를 이 컨트롤러 안에만 둬서 다른 컨트롤러의 프로그래밍 오류까지 400으로 바꾸지 않게 했다.

한계도 있다. 이 컨트롤러가 부른 경로에서 코드 버그로 나는 `IllegalArgumentException`(예: 시퀀스 상한과 `MAX_SEQUENCE` 불일치)도 400으로 보인다. 응답만 보면 구분이 안 되니 경고 로그를 남겨 추적할 수 있게 했다. 엔티티의 예외 메시지에는 입력값이 들어가지 않아(직접 확인) 로그로 예금주 이름이 새지 않는다. 응답에는 고정 문구만 쓴다.

## 2. `ROADMAP.md`

```diff
@@ -4,3 +4,3 @@
 
-- **현재 위치:** 2번 계좌 개설 진행 중. ①~③(테이블·엔티티·저장소·계좌번호 형식·개설 서비스)까지 완료했고, ④ 계정계 공개 API와 ⑤ 채널계 HTTP API가 남았다. 원장 테이블과 입출금은 아직 없다 (3번부터).
+- **현재 위치:** 2번 계좌 개설 완료. `POST /api/accounts`로 계좌를 개설한다(채널계 컨트롤러 → 계정계 정문 `AccountApi` → 서비스 → DB). 다음은 3번 입금 + 원장이고, 시작 전에 아래 "원장 설계 정책"을 정해야 한다.
 - **목표:** REST API를 만드는 연습이 아니라, 실제 금융 IT 시스템의 구조와 거래 처리 방식을 시뮬레이션하며 배운다. 계정계·채널계·대외계에 더해 복식부기 원장, 금융 전문통신, FEP, 가상 공동망, 영업일·마감, 대사·청산까지 다룬다. 기술을 쓰는 것 자체가 목적이 아니라, **그 기술이 왜 필요한지를 장애와 실패로 먼저 겪는 것**이 목적이다.
@@ -114,3 +114,3 @@ MSA와 Kafka는 **문제를 직접 재현한 뒤에** 도입한다. 처음부터
 
-### 2. 계좌 개설 🟡
+### 2. 계좌 개설 ✅
 - 개념: 엔티티 설계 (`protected` 기본 생성자, setter 없음, enum STRING 저장), Flyway 첫 테이블, `BigDecimal`, `NUMERIC(19,0)`, DB 시퀀스로 번호 발급, `Clock` 주입
@@ -129,4 +129,5 @@ MSA와 Kafka는 **문제를 직접 재현한 뒤에** 도입한다. 처음부터
   - ✅ 검토 반영 (규칙 위반 3건, 테스트 컨테이너 공유, 테스트 빈틈)
-  - ⬜ ④ 계정계 공개 API (`AccountApi`, 결과 객체 `AccountResult`. 서비스가 엔티티 대신 결과 객체를 돌려주게 바꾼다)
-  - ⬜ ⑤ 채널계 HTTP API (`POST /api/accounts`, 요청 검증으로 잘못된 입력은 400)
+  - ✅ ④ 계정계 공개 API (`AccountApi`, 결과 객체 `AccountResult`. 서비스가 엔티티 대신 결과 객체를 돌려준다)
+  - ✅ ⑤ 채널계 HTTP API (`POST /api/accounts`, 요청 검증으로 잘못된 입력은 400. 예금주 이름의 숨은 문자 거부)
+  - ✅ 주석 정리 (주석 규칙 변경: 왜·함정·업무 규칙·확인한 사실만)
 - 정할 것: 계좌 개설 요청이 두 번 오면 계좌가 두 개 생긴다. 개설에도 멱등키(9번)를 적용할지 9번 레슨에서 정한다
@@ -150,2 +151,3 @@ MSA와 Kafka는 **문제를 직접 재현한 뒤에** 도입한다. 처음부터
 - 재현: 잔액보다 큰 출금이 성공해 잔액이 음수 / 실패해도 500과 스택 트레이스가 나감
+- 정리할 것: 레슨 2 ⑤-c에서 `AccountController`에 둔 임시 `IllegalArgumentException` 처리기를 없애고, 엔티티의 입력 거부를 업무 오류(`BusinessException` + `ErrorCode`)로 바꾼다
 - 통과 기준: 잔액 부족이면 422 `ProblemDetail` + `code: INSUFFICIENT_BALANCE`, 잔액 변화 없음. 출금은 "차변 고객예금 / 대변 현금·결제성 자산" 전표로 기록하고, 차대 일치와 "고객예금 계정 잔액 = 계좌 잔액 합계"가 유지된다
```

**왜:** 레슨 2의 모든 단계를 마쳐 완료로 표시하고, 현재 위치를 "다음은 3번, 시작 전에 원장 설계 정책 결정"으로 바꿨다. 임시 처리기를 잊지 않도록 레슨 4에 "정리할 것"으로 적었다.

## 3. `docs/changes/02-account-open.md` (레슨 정리 문서)

④·⑤를 이어 썼다: 한눈에 보기에 ④-a~⑤-c, 파일별 변경에 `AccountResult`·`AccountApi`·`AccountController`, 엔티티 이름 규칙 갱신, 재현 → 수정 표에 6건, 면접 질문 Q13~Q17(정문, 정문의 readOnly 함정, 이중 검증, 조심할 문자, 201).

검증 지적으로 고친 문구: 2-7 서비스 발췌를 `AccountResult`·`toResult`를 쓰는 지금 코드로 바꿨고, `AccountStatus` 설명을 "나중에"에서 현재형으로, Q17의 "조회 API(7번)"를 "계좌 조회 API"로(7번은 조회가 아니다), ⑤의 한계 문구를 로그 내용까지 포함하도록 고쳤다.

---

## 테스트 변경 (코드는 생략)

| 파일 | 바꾼 것 | 왜 |
|---|---|---|
| `AccountControllerTest.java` | NUL, NBSP만 있는 이름, 가운데 줄바꿈 → 400 `ProblemDetail` 테스트 추가 | 요청 검증은 통과하고 엔티티가 거부하는 값의 HTTP 응답 확인 |
| `AccountControllerTest.java` | 위 테스트에 `$.detail == "Invalid account request."` 단언 추가 | 응답에 입력값이 섞이지 않고 고정 문구만 나가는지 확인 |
| `AccountControllerTest.java` | 전각 공백 테스트 주석 수정 | 엔티티는 `isBlank()`가 아니라 앞뒤 유니코드 공백을 지운 뒤 거부한다(⑤-b 이후 코드와 맞춤) |

## 재현 → 통과

- 테스트를 먼저 추가: `Status expected:<400 BAD_REQUEST> but was:<500 INTERNAL_SERVER_ERROR>`
- 컨트롤러 처리기 추가 후 통과

## 서브 에이전트 검증

규칙 준수와 문서 정합성을 따로 검토받아 8건을 반영했다.

| # | 지적 | 반영 |
|---|---|---|
| 1 | 처리기가 아무 기록도 안 남겨 시스템 오류가 400으로 가려져도 추적할 수 없다 | `log.warn` 추가. 메시지에 입력값이 없음을 확인 |
| 2 | 한계 주석의 예("시퀀스 범위 초과")가 실제 흐름과 다르다. 범위 초과는 DB가 먼저 막는다 | "시퀀스 상한과 `MAX_SEQUENCE` 불일치" 같은 코드 버그로 고침 |
| 3 | 임시 처리기를 없앨 시점이 ROADMAP에 없다 | 레슨 4에 "정리할 것" 추가 |
| 4 | 테스트가 응답 본문을 보지 않아 입력값 노출을 못 잡는다 | `$.detail` 단언 추가 |
| 5 | 전각 공백 테스트 주석이 ⑤-b 이전 설명(`isBlank()`) | 지금 엔티티 규칙으로 고침 |
| 6 | 레슨 문서 2-7 발췌가 엔티티를 돌려주던 옛 코드 | 지금 코드로 교체 |
| 7 | `AccountStatus` 설명이 "나중에 채널계가"로 미래형 | 현재형으로 |
| 8 | Q17의 "조회 API(7번)" 번호가 ROADMAP과 다르다 | 번호 삭제 |

반영 뒤 `./gradlew check --rerun-tasks` 종료 코드 0, 테스트 39개, 실패 0.

## 바뀐 파일

```
 M ROADMAP.md
 M docs/changes/02-account-open.md
 M src/main/java/com/pocketbank/channel/api/AccountController.java
 M src/test/java/com/pocketbank/channel/api/AccountControllerTest.java
?? docs/changes/02-account-open-5c.md
```

## 다음

- 레슨 3 입금 + 원장. 시작 전에 ROADMAP "원장 설계 정책"(기록 모델, 계정과목, 잔액 보관, 차대 검증 위치)을 정한다
