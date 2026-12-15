package com.pocketbank.shared;

import org.springframework.http.HttpStatus;

// 클라이언트는 문구가 아니라 이 이름(code)으로 분기한다. 그래서 이름은 한 번 내보내면 바꾸지 않는다
public enum ErrorCode {
    INVALID_REQUEST(HttpStatus.BAD_REQUEST, "요청 형식이 올바르지 않습니다"),
    NOT_FOUND(HttpStatus.NOT_FOUND, "요청한 API 가 없습니다"),
    METHOD_NOT_ALLOWED(HttpStatus.METHOD_NOT_ALLOWED, "지원하지 않는 요청 방식입니다"),
    // 토큰이 없거나 만료·위조됐다. 어느 쪽인지 알리지 않는다
    UNAUTHORIZED(HttpStatus.UNAUTHORIZED, "로그인이 필요합니다"),
    // 없는 아이디와 틀린 비밀번호를 나누지 않는다. 나누면 가입된 아이디를 캐낼 수 있다
    INVALID_CREDENTIALS(HttpStatus.UNAUTHORIZED, "아이디 또는 비밀번호를 확인해 주세요"),
    INVALID_REFRESH_TOKEN(HttpStatus.UNAUTHORIZED, "다시 로그인해 주세요"),
    LOGIN_ID_TAKEN(HttpStatus.CONFLICT, "이미 쓰고 있는 아이디입니다"),
    INVALID_OWNER_NAME(HttpStatus.BAD_REQUEST, "예금주 이름을 확인해 주세요"),
    INVALID_AMOUNT(HttpStatus.BAD_REQUEST, "금액을 확인해 주세요"),
    INVALID_CURSOR(HttpStatus.BAD_REQUEST, "거래 내역을 처음부터 다시 조회해 주세요"),
    SAME_ACCOUNT_TRANSFER(HttpStatus.BAD_REQUEST, "같은 계좌로는 이체할 수 없습니다"),
    // 계좌번호로 볼 수 없는 값(규칙: ValidAccountNumber)
    INVALID_ACCOUNT_NUMBER(HttpStatus.BAD_REQUEST, "계좌번호 형식을 확인해 주세요"),
    ACCOUNT_NOT_FOUND(HttpStatus.NOT_FOUND, "계좌를 찾을 수 없습니다"),
    // 다른 계좌의 거래도 이 코드다. 남의 거래가 있는지 알려 주지 않는다
    TRANSACTION_NOT_FOUND(HttpStatus.NOT_FOUND, "거래를 찾을 수 없습니다"),
    // 아래 둘은 금액 자체는 맞지만 지금 계좌 상태로는 처리할 수 없다. 형식 오류(400)와 나눠 422 로 둔다
    BALANCE_LIMIT_EXCEEDED(HttpStatus.UNPROCESSABLE_CONTENT, "잔액 한도를 넘어 입금할 수 없습니다"),
    INSUFFICIENT_BALANCE(HttpStatus.UNPROCESSABLE_CONTENT, "잔액이 부족합니다"),
    // 409 가 아니라 422 다. 409(CONCURRENT_TRANSACTION)는 "다시 보내면 된다"는 뜻으로 쓰는데, 상태 전이 거부는 다시 보내도 같다
    INVALID_STATUS_TRANSITION(HttpStatus.UNPROCESSABLE_CONTENT, "지금 계좌 상태에서는 처리할 수 없습니다"),
    ACCOUNT_BALANCE_REMAINING(HttpStatus.UNPROCESSABLE_CONTENT, "잔액이 남아 있어 해지할 수 없습니다"),
    ACCOUNT_SUSPENDED(HttpStatus.UNPROCESSABLE_CONTENT, "정지된 계좌에서는 출금·이체할 수 없습니다"),
    ACCOUNT_CLOSED(HttpStatus.UNPROCESSABLE_CONTENT, "해지된 계좌입니다"),
    // 이체에서 받는 계좌 때문에 거부됐다. ACCOUNT_CLOSED 로 답하면 보내는 사람은 자기 계좌가 해지된 것인지 알 수 없다
    TRANSFER_RECEIVER_CLOSED(HttpStatus.UNPROCESSABLE_CONTENT, "받는 계좌가 해지되어 이체할 수 없습니다"),
    // 한도 금액은 설정값이라 문구에 숫자를 넣지 않는다
    DAILY_TRANSFER_LIMIT_EXCEEDED(HttpStatus.UNPROCESSABLE_CONTENT, "하루 이체 한도를 넘어 이체할 수 없습니다"),
    // 거래 취소. 422 인 이유는 INVALID_STATUS_TRANSITION 과 같다
    TRANSACTION_ALREADY_CANCELED(HttpStatus.UNPROCESSABLE_CONTENT, "이미 취소된 거래입니다"),
    TRANSACTION_NOT_CANCELABLE(HttpStatus.UNPROCESSABLE_CONTENT, "취소할 수 없는 거래입니다"),
    // 같은 멱등키의 앞 송금 요청이 아직 돈을 묶는 중이다. 잠시 뒤 같은 키로 다시 보내면 결과를 받는다
    INTERBANK_TRANSFER_IN_PROGRESS(HttpStatus.CONFLICT, "같은 송금 요청을 처리하고 있습니다"),
    // 상대 은행이 거절했거나 요청이 닿지 않았다. 보류는 풀렸다. 거절 이유(상대 계좌 사정)는 알리지 않는다
    INTERBANK_TRANSFER_REJECTED(HttpStatus.UNPROCESSABLE_CONTENT, "받는 은행에서 송금을 처리하지 못했습니다"),
    CANCEL_PERIOD_EXPIRED(HttpStatus.UNPROCESSABLE_CONTENT, "거래한 영업일에만 취소할 수 있습니다"),
    // 이체 취소가 받은 계좌 때문에(잔액 부족, 정지·해지) 거부됐다. 이유를 나누지 않는다. 상대 계좌의 잔액·상태가 새어 나간다
    TRANSFER_CANCEL_REJECTED_BY_RECEIVER(HttpStatus.UNPROCESSABLE_CONTENT, "받은 계좌 사정으로 이체를 취소할 수 없습니다"),
    // 같은 멱등키로 내용(계좌·금액 등)이 다른 요청이 왔다. 앞 결과를 돌려주면 클라이언트는 이 요청이 처리된 줄 안다
    IDEMPOTENCY_KEY_REUSED(HttpStatus.UNPROCESSABLE_CONTENT, "같은 멱등키로 다른 요청을 보낼 수 없습니다"),
    // 요청 하나가 트랜잭션 하나라 롤백이 보장돼 다시 보내도 된다. 여러 트랜잭션으로 나뉘는 흐름에는 쓰지 않는다
    CONCURRENT_TRANSACTION(HttpStatus.CONFLICT, "처리 중인 다른 거래가 있습니다. 잠시 후 다시 시도해 주세요"),
    // 이번 요청은 처리되지 않았다: 한 트랜잭션짜리 요청이 DB 시간 상한을 넘겨 통째로 롤백됐거나, 서킷·동시 호출 상한에 걸려 보내지 않았다
    // 함정: 앞서 같은 키로 보낸 요청의 결과까지 말하지 않는다(그 요청은 결과 모름이었을 수 있다). 다시 보낼 때도 같은 멱등키를 쓴다
    SERVICE_BUSY(HttpStatus.SERVICE_UNAVAILABLE, "지금은 처리할 수 없습니다. 잠시 후 같은 요청으로 다시 시도해 주세요"),
    // 다른 우리 서비스가 답하지 않았다. 처리됐을 수 있다
    // 함정: 실패로 안내하면 고객이 새 멱등키로 다시 보내 두 번 처리된다. 같은 키로 다시 보내면 첫 결과를 받는다
    OUTCOME_UNKNOWN(HttpStatus.SERVICE_UNAVAILABLE, "처리 결과를 확인하지 못했습니다. 같은 요청으로 다시 보내 주세요"),
    // 내부 API 전용(대외계 ↔ 계정계). 대외계 복구 작업이 "보류 없음"을 확인하며 무효로 표시한 보류 번호로 늦게 묶으려 했다
    HOLD_VOIDED(HttpStatus.CONFLICT, "취소된 보류 번호입니다"),
    INTERNAL_ERROR(HttpStatus.INTERNAL_SERVER_ERROR, "일시적인 오류가 발생했습니다");

    private final HttpStatus status;
    private final String message;

    ErrorCode(HttpStatus status, String message) {
        this.status = status;
        this.message = message;
    }

    public HttpStatus status() {
        return status;
    }

    public String message() {
        return message;
    }
}
