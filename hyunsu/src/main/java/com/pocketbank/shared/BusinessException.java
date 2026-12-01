package com.pocketbank.shared;

import java.util.Objects;

// 업무 규칙이 거부한 요청(계좌 없음, 잔액 부족 등). 클라이언트가 고칠 수 있는 4xx 만 담는다
// RuntimeException 이어야 @Transactional 이 롤백한다. checked 예외는 기본적으로 롤백되지 않아 잔액만 바뀐 채 커밋될 수 있다
public class BusinessException extends RuntimeException {

    private final ErrorCode errorCode;
    private final RejectReason reason;

    public BusinessException(ErrorCode errorCode) {
        this(errorCode, RejectReason.UNSPECIFIED);
    }

    public BusinessException(RejectReason reason) {
        this(codeOf(reason), reason);
    }

    private BusinessException(ErrorCode errorCode, RejectReason reason) {
        super(errorCode.message());
        // 5xx 는 서버 장애라 예상 못 한 오류 처리기(ERROR 로그 + traceId)로 가야 한다
        if (!errorCode.status().is4xxClientError()) {
            throw new IllegalArgumentException("business error must be 4xx: " + errorCode);
        }
        this.errorCode = errorCode;
        this.reason = reason;
    }

    private static ErrorCode codeOf(RejectReason reason) {
        if (Objects.requireNonNull(reason) == RejectReason.UNSPECIFIED) {
            throw new IllegalArgumentException("use BusinessException(ErrorCode) when there is no reason");
        }
        return reason.errorCode();
    }

    public ErrorCode errorCode() {
        return errorCode;
    }

    public RejectReason reason() {
        return reason;
    }
}
