package com.pocketbank.shared;

// 성공·실패 공통 응답 모양. 클라이언트는 code 로 분기한다. 실패의 data 는 보통 null 이다(예외: traceId)
public record ApiResponse<T>(String code, String message, T data) {

    public static <T> ApiResponse<T> success(T data) {
        return new ApiResponse<>("SUCCESS", "success", data);
    }

    public static ApiResponse<Void> failure(ErrorCode errorCode) {
        return failure(errorCode, null);
    }

    public static <T> ApiResponse<T> failure(ErrorCode errorCode, T data) {
        return new ApiResponse<>(errorCode.name(), errorCode.message(), data);
    }
}
