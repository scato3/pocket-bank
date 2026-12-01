package com.pocketbank.shared;

// 업무 오류의 내부 거부 사유. 로그에만 남고 응답에는 나가지 않는다(응답은 ErrorCode 뿐)
// 자유 문자열이 아니라 enum 인 이유: 사유에 입력값(금액·이름·계좌번호)을 이어 붙이는 실수를 컴파일러가 막는다
// 사유가 자기 ErrorCode 를 갖는다. 코드와 사유를 따로 받으면 어긋난 짝(INVALID_AMOUNT + OWNER_NAME_TOO_LONG)도 컴파일된다
public enum RejectReason {
    // 사유를 붙이지 않은 거부. 정한 코드가 없어 BusinessException(ErrorCode) 만 쓴다
    UNSPECIFIED(null),

    OWNER_NAME_MISSING(ErrorCode.INVALID_OWNER_NAME),
    OWNER_NAME_BLANK(ErrorCode.INVALID_OWNER_NAME),
    OWNER_NAME_FORBIDDEN_CHARACTER(ErrorCode.INVALID_OWNER_NAME),
    OWNER_NAME_TOO_LONG(ErrorCode.INVALID_OWNER_NAME),

    AMOUNT_NOT_POSITIVE(ErrorCode.INVALID_AMOUNT),
    AMOUNT_OVER_MAXIMUM(ErrorCode.INVALID_AMOUNT),
    AMOUNT_HAS_FRACTION(ErrorCode.INVALID_AMOUNT);

    private final ErrorCode errorCode;

    RejectReason(ErrorCode errorCode) {
        this.errorCode = errorCode;
    }

    // UNSPECIFIED 면 null 이라 밖에 열지 않는다. BusinessException 만 쓴다
    ErrorCode errorCode() {
        return errorCode;
    }
}
