# 04. 출금 — 잔액 부족과 에러 처리 기본

- 진행: ①-a·①-b(`fc613d2`), ①-b2(`b82bfcb`), ①-c1(`a75ab4d`), ①-c2(`82ad38f`), ①-d1(`d6dd8f3`), ①-d2(`5836b71`), ①-d3(`c847259`), ②-a(`7363a16`), ②-b(`052b858`), ③-a(`b5201de`), ③-b(`470a3e1`) 커밋. 레슨 4 완료
- 검증: `./gradlew check` 종료 코드 0, 테스트 140개 통과(③-b 기준)
- 테스트 코드는 이 문서에 싣지 않는다. 무엇을 확인하는지만 적는다
- 묶음별 diff는 `04-withdrawal-1a.md`부터 있다

---

## 1. 한눈에 보기

| 단계 | 변경 | 이유 (한 줄) |
|---|---|---|
| ①-a | `ApiResponse` + `ErrorCode` + `GlobalExceptionHandler`: 모든 오류를 `{code, message, data}`로, 예상 못 한 오류는 500 + `data.traceId` | 프론트엔드가 오류를 한 방식으로 처리하고, 내부 예외 메시지와 요청 경로의 계좌번호는 응답으로 나가지 않는다 |
| ①-b | `AccountController`의 개설·입금 응답을 `ApiResponse.success()`로 감쌈 | 성공과 실패가 같은 모양이라 프론트의 응답 처리 코드가 하나로 끝난다 |
| ①-b2 | `HealthController` 응답도 `ApiResponse.success()`로 감쌈 | 같은 `/api/**` 아래에서 이 API만 다른 모양이면 프론트가 예외로 다뤄야 한다 |
| ①-c1 | `BusinessException` + 전역 처리기의 업무 오류 처리 | 업무 규칙이 거부한 요청을 `ErrorCode`에 정한 4xx와 `code`로 응답한다. 500으로 떨어지지 않는다 |
| ①-c2 | 없는 계좌 입금을 `IllegalArgumentException`(400) 대신 `BusinessException(ACCOUNT_NOT_FOUND)`(404)로 | 프론트가 "입력이 틀렸다"와 "계좌가 없다"를 `code`로 구분해 다른 안내를 보여 줄 수 있다 |
| ①-d1 | 엔티티가 이름을 거부하면 `BusinessException(INVALID_OWNER_NAME)`, 서버가 만든 값(계좌번호·개설 시각)은 `IllegalArgumentException` 그대로 | 고객이 고칠 수 있는 입력 오류(400)와 서버 버그(500)를 예외 종류로 나눈다 |
| ①-d2 | 금액 거부는 `BusinessException(INVALID_AMOUNT)`(400), 입금 후 잔액이 한도를 넘으면 `BALANCE_LIMIT_EXCEEDED`(422) | 프론트가 "금액을 다시 입력"과 "이 계좌엔 더 넣을 수 없음"을 `code`로 나눠 안내한다 |
| ①-d3 | `AccountController`의 임시 `IllegalArgumentException` 처리기 삭제 | 서버 버그가 400(고객 잘못)으로 숨지 않고 500 + `traceId` + ERROR 로그로 드러난다 |
| ②-a | `AccountEntity.withdraw`: 금액 규칙은 입금과 같고, 잔액보다 크면 `INSUFFICIENT_BALANCE`(422) | 잔액이 음수가 되지 않는다. 금액 오류와 잔액 부족을 `code`로 나눠 안내한다 |
| ②-b | 출금 전표(차변 고객예금 / 대변 현금) + V6에서 `entry_type` CHECK에 `WITHDRAWAL` 추가 | 출금도 원장에 남아, 원장 합계로 잔액을 다시 계산할 수 있다 |
| ③-a | `AccountService.withdraw`(`@Transactional`): 잔액 차감 + 출금 전표 저장, 정문 `AccountApi.withdraw` | 잔액과 원장이 함께 바뀌거나 함께 그대로다. 출금 뒤에도 대사가 맞는다 |
| ③-b | `POST /api/accounts/{accountNumber}/withdrawals`, 잔액 부족은 422 `INSUFFICIENT_BALANCE` | 프론트가 `code`로 "잔액이 부족합니다"를 안내하고, 실패해도 잔액은 그대로다 |

```json
{ "code": "SUCCESS", "message": "success", "data": { "accountNumber": "100-0000000001", "balance": 10000 } }
{ "code": "INSUFFICIENT_BALANCE", "message": "잔액이 부족합니다", "data": null }
{ "code": "INTERNAL_ERROR", "message": "일시적인 오류가 발생했습니다", "data": { "traceId": "3276008f-..." } }
```

고객이 "오류가 났어요"라고 문의하면 상담원은 `traceId`로 서버 로그를 찾는다. 로그에는 원래 예외와 스택 트레이스가 같은 `traceId`와 함께 남아 있다.

---

## 2. 파일별 변경

### 2-1. `ApiResponse` — 응답 봉투 (①-a)

```java
public record ApiResponse<T>(String code, String message, T data) {
    public static <T> ApiResponse<T> success(T data) { ... }
    public static ApiResponse<Void> failure(ErrorCode errorCode) { ... }
}
```

- **왜:** 성공과 실패가 같은 모양이면 프론트엔드의 응답 처리 코드가 하나로 끝난다. 분기는 `code`로 한다.
- **HTTP 상태는 그대로:** 실패를 200으로 보내면 로드밸런서, 모니터링, 재시도 로직이 모두 성공으로 본다. 5xx 장애가 대시보드에 나타나지 않는다.
- **실패의 `data`는 `null`:** `{}`로 보내면 프론트 타입 `data: T`에 빈 객체가 들어와 필드가 `undefined`가 된다. `null`이면 `T | null`로 분명하게 나뉜다.

### 2-2. `ErrorCode` — 안정적인 오류 이름 (①-a)

- **왜 문구가 아니라 코드인가:** 프론트가 `message === "잔액이 부족합니다"`로 분기하면, 문구를 고치거나 번역할 때 화면 분기가 깨진다. `code`는 한 번 내보내면 바꾸지 않는 약속이다.

### 2-3. `GlobalExceptionHandler` — 전역 오류 처리기 (①-a)

```java
@ExceptionHandler(Exception.class)
ResponseEntity<Object> handleUnexpected(Exception e) { ... }     // 아무도 안 잡은 예외 → 500 + traceId

@Override
protected ResponseEntity<Object> handleExceptionInternal(...) {   // Spring 기본 예외(400·404·405…) → 본문만 ApiResponse로
    ...
    if (statusCode.is5xxServerError()) return unexpected(ex, statusCode, headers);
    return json(statusCode, headers, ApiResponse.failure(toErrorCode(statusCode)));
}
```

- **`@RestControllerAdvice`:** 모든 컨트롤러에 공통으로 붙는 예외 처리기다. `ResponseEntityExceptionHandler`를 상속하면 Spring이 이미 아는 예외(요청 검증 실패, 없는 경로, 지원하지 않는 메서드 등)를 상태 코드별로 나눠 받을 수 있다.
- **없으면:** 처리기가 없는 예외는 서블릿 밖으로 나가 Spring Boot 기본 오류 응답이 된다. 예외 메시지에는 SQL이나 내부 값이 들어 있을 수 있다.
- **Spring 기본 본문을 버리는 이유:** Spring이 만든 기본 오류 본문은 요청 경로를 담는다(404 `detail`: `"No static resource <경로>."`, `instance`: 요청 경로). 이 프로젝트의 경로에는 계좌번호가 들어간다.
- **Content-Type 고정:** 정하지 않으면 Spring은 요청의 `Accept`에 맞는 형식을 고른다. `Accept: text/plain`이면 JSON 본문을 쓸 수 없어 처리기 자체가 실패했다.
- **4xx와 5xx:** 4xx는 클라이언트가 고칠 수 있는 오류다(잘못된 입력, 잔액 부족). 5xx는 서버 버그나 장애다. 5xx만 ERROR 로그와 `traceId`를 남기고, 나중에 Sentry로 보낸다(레슨 10). 잔액 부족까지 알림으로 보내면 진짜 장애를 놓친다.

### 2-4. `AccountController` — 성공 응답 감싸기 (①-b)

```java
@PostMapping
@ResponseStatus(HttpStatus.CREATED)
ApiResponse<AccountResponse> open(@Valid @RequestBody OpenAccountRequest request) {
    return ApiResponse.success(AccountResponse.from(accountApi.open(request.ownerName())));
}
```

- **API 전용 형식은 그대로:** `AccountResponse`(record)를 봉투의 `data`에 넣는다. 엔티티나 계정계 결과가 응답에 직접 나가지 않는 건 이전과 같다.
- **HTTP 상태도 그대로:** 개설은 201, 입금은 200이다. 봉투는 본문 모양만 바꾼다.
- **모듈 의존 허용:** 채널계는 `allowedDependencies`에 적힌 모듈만 쓸 수 있다. `"shared"`를 넣지 않으면 `ModularityTest`가 실패한다(직접 확인). 허용 목록을 두는 이유는 채널계가 몰래 다른 모듈 내부를 쓰지 못하게 하기 위해서다.

### 2-5. `BusinessException` — 업무 오류 (①-c1)

```java
public class BusinessException extends RuntimeException {
    private final ErrorCode errorCode;
    public BusinessException(ErrorCode errorCode) { super(errorCode.message()); this.errorCode = errorCode; }
}

@ExceptionHandler(BusinessException.class)
ResponseEntity<Object> handleBusiness(BusinessException e) {
    log.info("business error code={}", e.errorCode());
    return json(e.errorCode().status(), new HttpHeaders(), ApiResponse.failure(e.errorCode()));
}
```

- **업무 오류와 예상 못 한 오류를 나누는 이유:** "잔액이 부족합니다"는 고객이 금액을 바꾸면 해결되는 정상적인 거절이다. NPE나 DB 연결 끊김은 개발자가 고쳐야 하는 장애다. 둘을 같은 500·ERROR로 다루면 장애 알림이 정상 거절로 뒤덮여 진짜 장애를 놓친다.
- **어떤 상태 코드인지는 `ErrorCode`가 정한다:** 서비스는 `throw new BusinessException(ErrorCode.ACCOUNT_NOT_FOUND)`만 쓴다. 응답을 만드는 건 처리기다. 다만 `ErrorCode`가 `HttpStatus`를 품고 있어 서비스가 HTTP와 완전히 떨어진 건 아니다. 계층을 더 엄격히 나누려면 상태 코드를 처리기 쪽 표로 옮기면 된다. 이 프로젝트는 코드와 상태를 한곳에서 보는 편을 골랐다.
- **`RuntimeException`인 이유:** Spring의 `@Transactional`은 기본적으로 unchecked 예외에만 롤백한다. checked 예외로 만들면 잔액을 바꾼 뒤 던져도 그대로 커밋될 수 있다.
- **4xx만 담는다:** 생성자가 5xx `ErrorCode`를 거부한다. 5xx를 업무 오류로 던지면 INFO 로그만 남고 `traceId` 없이 500이 나가, 장애를 놓친다.
- **하위 클래스(`AccountNotFoundException` 등)를 만들지 않은 이유:** 응답에 필요한 정보는 `ErrorCode` 하나로 충분하다. 오류마다 클래스를 만들면 파일만 늘어난다. 오류에 따라 다른 추가 정보가 필요해지면 그때 나눈다.
- **처리기 선택:** 같은 처리기 안에서는 예외 계층에서 더 가까운 처리기가 먼저 선택된다. `BusinessException`은 `Exception.class`보다 가까우므로 업무 오류는 `handleBusiness`로 간다. 이 처리기가 없으면 `handleUnexpected`로 떨어져 500이 된다(테스트로 확인).

### 2-6. `AccountService` — 없는 계좌는 업무 오류 (①-c2)

```java
AccountEntity account = accountRepository
        .findByAccountNumber(accountNumber)
        .orElseThrow(() -> new BusinessException(ErrorCode.ACCOUNT_NOT_FOUND));
```

- **전:** `IllegalArgumentException`이라 컨트롤러의 임시 처리기가 400 "Invalid account request."로 응답했다. 금액이 소수인 경우와 계좌가 없는 경우를 프론트가 구분할 수 없었다.
- **후:** 404 `ACCOUNT_NOT_FOUND`. 화면은 "계좌번호를 다시 확인해 주세요"처럼 따로 안내할 수 있다.
- **계좌가 있는지 알려 줘도 되나:** 은행도 이체 전 수취인 조회로 알려 주는 정보다. 계좌번호를 하나씩 대 보는 열거 공격은 404를 숨기는 대신 인증·호출 횟수 제한·마스킹으로 막는다(레슨 22·23).

### 2-7. `AccountEntity` — 고객 입력 오류와 서버 버그 나누기 (①-d1)

```java
// 계좌번호는 서버가 만든 값이라 틀리면 버그(500)이고, 이름은 고객 입력이라 업무 오류(400)다
account.accountNumber = requireText(accountNumber, ACCOUNT_NUMBER_MAX_LENGTH,
        reason -> new IllegalArgumentException("accountNumber " + reason));
account.ownerName = requireText(ownerName, OWNER_NAME_MAX_LENGTH,
        reason -> new BusinessException(ErrorCode.INVALID_OWNER_NAME));
```

- **왜 나누나:** 같은 "빈 문자열" 검사라도 누가 넣은 값이냐에 따라 의미가 다르다. 고객이 이름을 비우면 "이름을 확인해 주세요"(400)로 안내하면 된다. 서버가 계좌번호를 비워서 만들었다면 코드 버그라, 개발자가 알아야 한다(500 + ERROR 로그 + `traceId`).
- **전에는:** 둘 다 `IllegalArgumentException`이라 컨트롤러의 임시 처리기가 모두 400으로 바꿨다. 서버 버그가 고객 잘못처럼 보였다.
- **검사 로직은 하나로:** 공백 제거·숨은 문자·글자 수 검사는 그대로 공유하고, 실패했을 때 어떤 예외를 던질지만 호출하는 쪽이 넘긴다(`Function<String, RuntimeException>`).
- **①-d1 시점에는 과도기였다:** 계좌번호 쪽 `IllegalArgumentException`은 임시 처리기가 400으로 바꿨다. ①-d3에서 처리기를 지워 500이 됐다(2-9).

### 2-8. `AccountEntity` — 금액 거부와 잔액 한도 (①-d2)

```java
BigDecimal newBalance = balance.add(won);
if (newBalance.compareTo(MAX_BALANCE) > 0) {
    throw new BusinessException(ErrorCode.BALANCE_LIMIT_EXCEEDED); // 422
}
...
if (stripped.scale() > 0) {
    throw new BusinessException(ErrorCode.INVALID_AMOUNT); // 400
}
```

- **예시:** 잔액 0원 계좌에 100.5원을 넣으면 `INVALID_AMOUNT`다. 금액을 고쳐 다시 보내면 된다. 잔액이 최댓값(19자리 9)인 계좌에 1원을 넣으면 `BALANCE_LIMIT_EXCEEDED`다. 금액 형식은 맞지만 이 계좌 상태로는 받을 수 없다.
- **400과 422를 나눈 이유:** 400은 "요청 자체가 틀렸다", 422는 "요청은 읽었지만 지금 상태로는 처리할 수 없다"다. 프론트는 앞의 것엔 입력창 오류를, 뒤의 것엔 안내 문구를 보여 준다. 출금의 잔액 부족(③)도 같은 422 쪽이다.
- **금액 오류 code가 두 갈래:** null·0·음수는 컨트롤러 `@Valid`에서 먼저 걸려 `INVALID_REQUEST`, 소수·최댓값 초과는 엔티티에서 `INVALID_AMOUNT`다. 레슨 10에서 0·음수도 `INVALID_AMOUNT`로 가도록 검증 오류 매핑을 고친다. 이때도 컨트롤러·엔티티 검증은 둘 다 남긴다. 채널계는 잘못된 요청을 계정계에 넘기기 전에 막고, 계정계는 채널계를 믿지 않고 스스로 지킨다(사용자 결정).
- **Spring 7 이름:** 422는 `HttpStatus.UNPROCESSABLE_CONTENT`다. RFC 9110에서 이름이 바뀌어 `UNPROCESSABLE_ENTITY`는 지원 중단(deprecated)됐다.
- **롤백:** `BusinessException`은 `RuntimeException`이라 서비스의 `@Transactional`이 롤백한다. 테스트로 원장이 쓰이지 않고 잔액이 그대로인지 본다.
- **잃은 것:** 소수·0 이하·최댓값 초과가 모두 `INVALID_AMOUNT` 하나라 로그에서 어떤 이유로 거부됐는지 알 수 없다(이름도 같다). 사유 로그는 레슨 10(관측성)으로 미뤘다(사용자 결정).


### 2-9. `AccountController` — 임시 처리기 삭제 (①-d3)

```diff
-    @ExceptionHandler(IllegalArgumentException.class)
-    ProblemDetail handleInvalidInput(IllegalArgumentException e) {
-        log.warn("account request rejected: {}", e.getMessage());
-        return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, "Invalid account request.");
-    }
```

- **예시:** 계좌가 100억 개를 넘어 계좌번호 시퀀스가 자릿수를 넘으면 `AccountNumber.format`이 `IllegalArgumentException`을 던진다. 고객은 잘못한 게 없다.
- **처리기가 있을 때:** 400 "Invalid account request."가 나갔다. 고객은 입력을 고쳐도 계속 실패하고, 서버 로그는 WARN이라 장애 알림이 울리지 않는다. 버그가 고객 잘못으로 숨는다.
- **지운 뒤:** 컨트롤러 안의 처리기가 없으니 예외가 전역 처리기의 `Exception` 처리기로 간다. 500 + `data.traceId` + ERROR 로그(스택 포함)다. 고객 문의가 오면 `traceId`로 로그를 찾는다.
- **지울 수 있었던 이유:** ①-c2·①-d1·①-d2에서 고객 입력 거부(계좌 없음·이름·금액·잔액 한도)를 모두 `BusinessException`으로 옮겼다. 남은 `IllegalArgumentException`은 계좌번호 생성·개설 시각·원장 불변식처럼 서버가 만든 값의 검사뿐이다.
- **테스트 방법:** 실제 요청으로는 서버 버그를 일으키기 어렵다. `@WebMvcTest`로 컨트롤러만 띄우고 정문 `AccountApi`를 `@MockitoBean`(가짜)으로 바꿔 예외를 던지게 했다. 전역 처리기(`@RestControllerAdvice`)는 웹 슬라이스에 함께 올라온다.


### 2-10. `AccountEntity.withdraw` — 출금 규칙 (②-a)

```java
BigDecimal withdraw(BigDecimal amount) {
    BigDecimal won = requireWholeWon(amount);            // 입금과 같은 금액 규칙 → INVALID_AMOUNT
    if (balance.compareTo(won) < 0) {
        throw new BusinessException(ErrorCode.INSUFFICIENT_BALANCE); // 422
    }
    this.balance = balance.subtract(won);
    return won;                                          // 원장에 적을 정수 금액
}
```

- **예시:** 잔액 1,000원 계좌에서 1,001원을 출금하면 `INSUFFICIENT_BALANCE`(422)이고 잔액은 그대로 1,000원이다. 1,000원은 출금되어 0원이 된다(경계).
- **검사가 없으면:** 엔티티의 잔액이 −1원이 된다. 저장할 때 V1의 `ck_accounts_balance_non_negative`(`balance >= 0`)가 마지막으로 막지만, 그 예외는 업무 오류가 아니라 DB 오류라 500이 된다. 고객에게 "잔액이 부족합니다"로 안내하려면 엔티티가 먼저 거부해야 한다.
- **검사 순서:** 금액 형식을 먼저 본다. 잔액 0원 계좌에 100.5원을 출금하면 "잔액 부족"이 아니라 "금액을 확인해 주세요"가 맞는 안내다.
- **`compareTo`로 비교:** `equals`는 scale까지 비교해서 `1000`과 `1000.0`을 다르다고 본다. 금액 크기는 `compareTo`로만 비교한다.
- **422인 이유:** 금액은 맞지만 지금 잔액으로는 처리할 수 없다. 입금해서 잔액이 늘면 같은 요청이 성공한다(①-d2의 `BALANCE_LIMIT_EXCEEDED`와 같은 쪽).
- **아직 안 막는 것:** 잔액 확인과 차감이 같은 락 안에 있어야 한다. 지금은 잔액 1,000원 계좌에 800원 출금 두 건이 동시에 오면 둘 다 1,000원을 보고 통과해 각자 잔액을 200원으로 덮어쓸 수 있다. 1,600원이 나갔는데 잔액은 200원이다(lost update). 음수가 아니라 DB CHECK도 못 막는다. 레슨 5(비관적 락)에서 재현하고 막는다.


### 2-11. 출금 전표와 V6 (②-b)

```java
// 입금의 반대 방향: 은행이 돌려줄 부채(고객예금)가 줄어 차변, 나간 현금은 자산 감소라 대변
static JournalEntryEntity withdrawal(long accountId, BigDecimal amount, Instant postedAt) {
    return of(EntryType.WITHDRAWAL, postedAt, List.of(
            new Line(LedgerAccount.CUSTOMER_DEPOSIT, accountId, Side.DEBIT, amount),
            new Line(LedgerAccount.CASH, null, Side.CREDIT, amount)));
}
```

```sql
-- V6
ALTER TABLE journal_entries DROP CONSTRAINT ck_journal_entries_entry_type;
ALTER TABLE journal_entries
    ADD CONSTRAINT ck_journal_entries_entry_type CHECK (entry_type IN ('DEPOSIT', 'WITHDRAWAL'));
```

- **예시:** 1,000원 입금 뒤 300원 출금. 원장에는 두 전표가 남는다.

  | 전표 | 차변 | 대변 |
  |---|---|---|
  | 입금 | 현금 1,000 | 고객예금(계좌) 1,000 |
  | 출금 | 고객예금(계좌) 300 | 현금 300 |

  고객예금은 부채라 대변이 늘어나는 쪽이다. 계좌의 고객예금 잔액 = 대변 1,000 − 차변 300 = 700원으로 계좌 잔액과 같다. 현금(자산)도 차변 1,000 − 대변 300 = 700원이다.
- **방향을 음수로 적지 않는 이유:** "고객예금 −300"으로 적지 않고 차변·대변으로만 방향을 나타낸다(V3의 `amount > 0`). 음수를 허용하면 같은 거래를 두 가지로 적을 수 있어 합계 규칙이 흐려진다.
- **V3을 고치지 않고 V6을 만든 이유:** 이미 적용된 마이그레이션을 고치면 Flyway 체크섬이 달라져 기존 DB에서 앱이 시작되지 않는다. 그래서 제약을 지우고 같은 이름으로 다시 만든다.
- **enum만 바꾸면:** 컴파일과 엔티티 테스트는 통과하지만, 저장할 때 DB CHECK가 거부한다. 실제 DB(Testcontainers)로 저장하는 테스트가 있어야 잡힌다.
- **큰 테이블이라면:** `ADD CONSTRAINT … CHECK`는 테이블을 잠근 채 기존 행을 모두 검사한다. 운영 규모에서는 `NOT VALID`로 먼저 추가하고(새 행만 검사) `VALIDATE CONSTRAINT`로 따로 검사해 잠금 시간을 줄인다. 지금 규모에서는 한 번에 한다.
- **빠뜨림을 막는 테스트:** `EntryType`의 모든 값을 DB에 넣어 보는 테스트를 두었다. 다음 전표 종류(이체 등)를 enum에 넣고 마이그레이션을 빠뜨리면 바로 실패한다.
- **다른 검사는 그대로 맞는다:** 차대 일치 트리거(V4)는 방향과 상관없이 합계만 보고, 고객예금 줄에만 계좌가 있어야 한다는 V3 CHECK도 출금 전표가 지킨다.


### 2-12. `AccountService.withdraw` — 잔액과 원장을 한 트랜잭션으로 (③-a)

```java
@Transactional
public AccountResult withdraw(String accountNumber, BigDecimal amount) {
    AccountEntity account = accountRepository.findByAccountNumber(accountNumber)
            .orElseThrow(() -> new BusinessException(ErrorCode.ACCOUNT_NOT_FOUND));
    BigDecimal won = account.withdraw(amount);
    journalEntryRepository.save(JournalEntryEntity.withdrawal(account.getId(), won, Instant.now(clock)));
    return toResult(account);
}
```

- **예시:** 1,000원 계좌에서 300원 출금. 계좌 잔액 700원, 원장에 [고객예금 차변 300 / 현금 대변 300] 전표가 남는다. 대사(`LedgerReconciliation`)로 원장 잔액(대변 1,000 − 차변 300)과 계좌 잔액이 같은지 확인한다.
- **트랜잭션이 없으면:** 조회한 계좌가 영속성 컨텍스트에서 떨어져 잔액 변경이 저장되지 않는다(테스트에서 1,000원 그대로). 이를 `save`로 메우면 잔액 저장과 원장 저장이 따로 커밋돼, 원장 저장이 실패해도 잔액만 줄어든다. 입금과 같은 이유다(레슨 3).
- **잔액 부족이면:** 엔티티가 잔액을 바꾸기 전에 `BusinessException`을 던지고 원장 저장 줄까지 가지 않는다. `RuntimeException`이라 트랜잭션도 롤백된다.
- **정문(`AccountApi`):** 채널계는 계정계 내부(`domain` 패키지)를 직접 부르지 않고 정문만 부른다. 정문은 전달만 하고 트랜잭션은 서비스가 연다.


### 2-13. `AccountController` — 출금 API (③-b)

```java
@PostMapping("/{accountNumber}/withdrawals")
ApiResponse<AccountResponse> withdraw(
        @PathVariable String accountNumber, @Valid @RequestBody WithdrawalRequest request) {
    return ApiResponse.success(AccountResponse.from(accountApi.withdraw(accountNumber, request.amount())));
}
```

| 요청 (잔액 1,000원) | HTTP | `code` | 잔액 |
|---|---|---|---|
| `{"amount": 300}` | 200 | `SUCCESS`, `data.balance` 700 | 700 |
| `{"amount": 1001}` | 422 | `INSUFFICIENT_BALANCE` "잔액이 부족합니다" | 1,000 |
| `{}`, `null`, `0`, `-1000` | 400 | `INVALID_REQUEST`(요청 검증) | 1,000 |
| `100.5`, 최댓값 초과, `1E+2147483647` | 400 | `INVALID_AMOUNT`(엔티티) | 1,000 |
| 없는 계좌 | 404 | `ACCOUNT_NOT_FOUND`(응답에 계좌번호 없음) | — |

- **오류 처리 코드가 컨트롤러에 없다:** ①에서 만든 `BusinessException` + 전역 처리기 덕분에 출금 API는 성공 경로만 적는다. 잔액 부족을 422로 바꾸는 코드는 `ErrorCode` 한 줄이다.
- **요청 형식을 입금과 따로 둔 이유:** 지금은 `amount` 하나로 같지만, 한 record를 같이 쓰면 한쪽에 필드를 더할 때 다른 API 계약도 함께 바뀐다.
- **아직 위험한 것:** 인증이 없어 계좌번호만 알면 누구나 출금할 수 있다(레슨 22). 같은 요청을 다시 보내면 두 번 출금된다(레슨 9 멱등키). 동시 출금은 lost update가 난다(레슨 5). 학습 단계라 외부에 열지 않는다.

---

## 3. 재현 → 수정 기록

| 재현 (실패) | 수정 | 결과 |
|---|---|---|
| 테스트 전용 컨트롤러가 던진 예외가 MockMvc 밖으로 나감(`ServletException`) | `@ExceptionHandler(Exception.class)` → 500 + `traceId` | 통과 |
| 요청 검증 400의 `instance`가 `/test/accounts/100-1234567890`이고, 없는 경로 404의 `detail`에 경로가 들어감 | Spring 기본 본문을 버리고 `ApiResponse`로 응답 | 통과 |
| `MissingPathVariable` 500에 `traceId`가 없음 | `handleExceptionInternal`에서 5xx를 예상 못 한 오류로 처리 | 통과 |
| `Accept: text/plain`이면 처리기가 실패함 | 응답 Content-Type을 JSON으로 고정 | 통과 |
| 개설·입금 응답에 `$.code`·`$.data`가 없음(9개 실패) | 컨트롤러가 `ApiResponse.success()`로 감싸 응답 | 통과 |
| 채널계가 `shared`를 쓰자 `ModularityTest` 실패 | `allowedDependencies`에 `"shared"` 추가 | 통과 |
| 헬스 체크 응답에 `$.code`·`$.data`가 없음(1개 실패) | `HealthController`가 `ApiResponse.success()`로 감싸 응답 | 통과 |
| `BusinessException(NOT_FOUND)`를 던지면 404가 아니라 500 | `@ExceptionHandler(BusinessException.class)` 추가 | 통과 |
| `BusinessException(INTERNAL_ERROR)`가 만들어짐 | 생성자에서 4xx가 아니면 거부 | 통과 |
| 없는 계좌 입금: 서비스는 `IllegalArgumentException`, API는 404 대신 400 | `AccountService`가 `BusinessException(ACCOUNT_NOT_FOUND)`를 던짐 | 통과 |
| 이름 거부가 `IllegalArgumentException`, API는 `code` 없는 `ProblemDetail`(7개 실패) | 엔티티가 이름 거부에 `BusinessException(INVALID_OWNER_NAME)`을 던짐 | 통과 |
| 금액 거부·잔액 한도 초과가 `IllegalArgumentException`, API는 `ProblemDetail` 400(9개 실패) | 엔티티가 `INVALID_AMOUNT`·`BALANCE_LIMIT_EXCEEDED`를 던짐 | 통과 |
| 정문이 서버 버그(`IllegalArgumentException`)를 던지면 500이 아니라 `ProblemDetail` 400(1개 실패) | 컨트롤러의 임시 처리기 삭제 | 통과 |
| 검사 없는 `withdraw`: 잔액 1000원에서 1001원 출금이 통과해 잔액 −1, 0·소수 금액도 통과(3개 실패) | 금액 검사(`requireWholeWon`) 후 `compareTo`로 잔액 비교, 부족하면 `INSUFFICIENT_BALANCE` | 통과 |
| enum에만 `WITHDRAWAL`을 넣고 출금 전표를 저장하자 `ck_journal_entries_entry_type` 위반(`DataIntegrityViolationException`) | V6에서 CHECK를 지우고 `WITHDRAWAL`을 포함해 다시 만듦 | 통과 |
| 트랜잭션·원장 없는 첫 `withdraw`: 전표가 없고, 트랜잭션 밖에서는 잔액 변경이 저장되지 않음(1000 그대로), 원장 저장 실패를 만들어도 예외가 없음(3개 실패) | `@Transactional` + `JournalEntryEntity.withdrawal` 저장 | 통과 |
| 출금 API가 없어 모든 출금 요청이 404 `NOT_FOUND`(7개 실패) | 컨트롤러에 출금 엔드포인트 추가 | 통과 |

---

## 4. 면접 예상 질문

**Q1. API 응답 형식을 어떻게 통일했나요?**
성공과 실패 모두 `{code, message, data}` 봉투로 보냅니다. 실패도 HTTP 상태는 4xx·5xx를 그대로 써서 인프라와 모니터링이 실패를 알아보게 하고, 클라이언트는 `code` 문자열로 분기합니다. 표준 형식으로 RFC 9457 `ProblemDetail`도 있습니다. 성공 응답과 모양을 맞추려고 봉투를 골랐습니다.

**Q2. 실패 응답도 200으로 주면 안 되나요?**
프론트 분기는 단순해지지만, 로드밸런서·APM·재시도 로직은 HTTP 상태로 성공과 실패를 판단합니다. 모두 200이면 서버 장애가 지표에 잡히지 않고, 재시도해야 할 실패를 재시도하지 않습니다.

**Q3. 500 응답에 예외 메시지를 그대로 주면 왜 안 되나요?**
예외 메시지에는 SQL, 테이블 이름, 입력값 같은 내부 정보가 들어갈 수 있습니다. 응답에는 고정 문구와 `traceId`만 주고, 상세 내용은 같은 `traceId`로 서버 로그에만 남깁니다.

**Q4. `@ExceptionHandler(Exception.class)`를 두면 400·404 같은 Spring 기본 예외까지 500으로 바뀌지 않나요?**
같은 처리기 빈 안에서는 예외 계층에서 더 가까운 처리기가 먼저 선택됩니다. `ResponseEntityExceptionHandler`가 기본 예외 타입을 하나하나 선언해 두었기 때문에, 그 예외들은 원래 상태 코드로 처리됩니다. `Exception.class`는 아무도 잡지 않은 예외만 받습니다.

**Q5. 오류 응답으로 개인정보가 새는 경로를 하나 들어 보세요.**
Spring 기본 오류 본문은 요청 경로를 담습니다(`instance`, 없는 경로 404의 `detail`). 경로에 계좌번호 같은 식별자가 있으면 그대로 응답에 실립니다. 그래서 기본 본문을 버리고 고정 문구만 보냅니다.

**Q6. 성공 응답까지 봉투로 감싸면 뭐가 좋고 뭐가 아쉬운가요?**
프론트는 `code`·`message`·`data` 한 모양만 다루면 되고, 공통 응답 처리 코드를 하나로 만들 수 있습니다. 대신 본문이 한 겹 깊어지고(`data.balance`), HTTP 상태만으로 충분한 정보를 `code: "SUCCESS"`로 한 번 더 보냅니다. 이 프로젝트는 프론트 처리의 일관성을 골랐습니다.

**Q7. 업무 오류와 시스템 오류를 왜 나누나요?**
업무 오류(잔액 부족, 계좌 없음)는 클라이언트가 고칠 수 있는 4xx이고, 시스템 오류(NPE, DB 장애)는 서버가 고쳐야 하는 5xx입니다. 업무 오류는 INFO로만 남기고 알림을 보내지 않고, 시스템 오류만 ERROR 로그와 Sentry로 보냅니다. 섞으면 하루 수천 건의 잔액 부족이 알림을 덮어 진짜 장애를 놓칩니다.

**Q8. 업무 예외를 checked 예외로 만들면 어떤 문제가 있나요?**
Spring `@Transactional`은 기본적으로 `RuntimeException`과 `Error`에만 롤백합니다. checked 예외는 던져도 커밋됩니다. 출금 도중 잔액을 바꾼 뒤 checked 예외를 던지면 잔액 변경이 그대로 저장될 수 있습니다. `rollbackFor`를 매번 붙이는 대신 업무 예외를 `RuntimeException`으로 만듭니다.

**Q9. 없는 계좌에 404를 주면 계좌번호를 하나씩 대 보는 공격에 쓰이지 않나요?**
쓰일 수 있습니다. 하지만 은행도 이체 전에 수취인 조회로 계좌가 있는지와 가린 예금주 이름을 보여 줍니다. 그래서 응답을 숨기기보다 인증, 사용자별 호출 횟수 제한, 이름 마스킹으로 막습니다. 오히려 지금 코드에서 더 큰 문제는 인증 없이 입금하면 응답에 예금주 이름과 잔액이 그대로 실린다는 점이고, 인증·마스킹 레슨에서 막습니다.

**Q10. 같은 검증 실패인데 어떤 건 400, 어떤 건 500으로 응답하는 이유는?**
값을 누가 만들었는지가 기준입니다. 고객이 넣은 이름이 비었으면 고객이 고칠 수 있는 400입니다. 서버가 만든 계좌번호가 비었으면 서버 코드 버그라 500으로 내고 ERROR 로그와 `traceId`를 남깁니다. 서버 버그를 400으로 내면 고객 잘못처럼 보여 아무도 버그를 알아채지 못합니다.

**Q11. 400과 422는 어떻게 나누나요?**
400은 요청 자체가 틀린 경우입니다(금액이 소수, 형식이 안 맞음). 고객이 입력을 고쳐 다시 보내면 됩니다. 422는 요청은 올바른데 지금 상태 때문에 처리할 수 없는 경우입니다(잔액 한도 초과, 잔액 부족). 같은 요청이라도 계좌 상태가 바뀌면 성공할 수 있습니다. 둘을 나누면 프론트가 입력창 오류와 상황 안내를 `code`·상태만 보고 다르게 보여 줄 수 있습니다.

**Q12. 컨트롤러마다 `@ExceptionHandler`를 두지 않고 전역 처리기 하나로 모은 이유는?**
컨트롤러 안의 처리기는 전역 처리기보다 먼저 선택됩니다. 그래서 한 컨트롤러에 넓은 처리기(`IllegalArgumentException` 전체)가 있으면, 그 컨트롤러에서 난 서버 버그까지 400으로 바뀌어 장애 알림에서 빠집니다. 오류 응답 형식도 컨트롤러마다 달라집니다. 업무 오류는 `BusinessException` + `ErrorCode`로 던지고, 응답으로 바꾸는 일은 전역 처리기 한 곳에서만 합니다.

**Q13. 잔액 부족 검사를 엔티티에 두는 이유는? 서비스에서 `if`로 확인해도 되지 않나요?**
잔액을 바꾸는 곳이 `withdraw()` 하나뿐이라 검사도 그 안에 두면 빠뜨릴 수 없습니다. 서비스에서 확인하면 이체·자동이체처럼 출금 경로가 늘어날 때마다 같은 `if`를 다시 써야 하고, 하나라도 빠지면 DB의 `balance >= 0` CHECK에 걸려 고객은 "잔액 부족" 대신 500을 받습니다. 다만 엔티티 검사만으로는 동시 요청을 막지 못합니다. 두 요청이 같은 잔액을 읽으면 둘 다 통과하므로, 잔액을 읽을 때 행을 잠가야 합니다(레슨 5).

**Q14. 출금을 원장에 어떻게 적나요? 금액을 음수로 적으면 안 되나요?**
출금은 입금의 반대 방향 전표입니다. 차변 고객예금(은행이 돌려줄 부채가 줄어듦), 대변 현금(자산이 나감)으로 같은 금액을 적습니다. 금액은 항상 양수이고 방향은 차변·대변으로만 나타냅니다. 음수를 허용하면 "차변 −300"과 "대변 300"처럼 같은 거래를 두 가지로 적을 수 있어서, 차대 합계 검사와 계정 잔액 계산이 표기 방식에 따라 달라집니다.

**Q15. 잔액 변경과 원장 기록을 한 트랜잭션으로 묶지 않으면 어떤 일이 생기나요?**
원장 저장이 실패했는데 잔액만 줄어든 상태로 커밋될 수 있습니다. 고객 돈은 나갔는데 왜 나갔는지 기록이 없어서, 원장으로 잔액을 다시 계산하면 계좌 잔액과 어긋납니다(대사 불일치). 반대로 잔액 저장이 실패하고 원장만 남아도 어긋납니다. 둘을 한 트랜잭션에 넣으면 둘 다 반영되거나 둘 다 롤백됩니다. 테스트에서는 원장 저장소가 예외를 던지게 만들어, 잔액이 그대로인지 확인합니다.

**Q16. 출금 API를 지금 상태로 운영에 내놓으면 어떤 문제가 있나요?**
세 가지입니다. 첫째, 인증과 계좌 소유자 확인이 없어 계좌번호만 알면 누구나 출금할 수 있습니다. 둘째, 멱등키가 없어 네트워크 타임아웃 뒤 클라이언트가 다시 보내면 두 번 출금됩니다. 셋째, 잔액을 락 없이 읽어서 동시 출금 두 건이 같은 잔액을 보고 함께 통과할 수 있습니다(lost update). 각각 인증(레슨 22), 멱등키(레슨 9), 비관적 락(레슨 5)으로 막습니다.
