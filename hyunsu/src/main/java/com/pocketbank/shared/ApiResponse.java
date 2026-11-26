package com.pocketbank.shared;

// 성공·실패 모두 같은 모양으로 응답한다. 클라이언트는 code 로 분기하고, 성공·실패 자체는 HTTP 상태 코드로도 알 수 있다
// 실패의 data 는 보통 null 이다. 추가 정보가 있을 때만 싣는다(예상 못 한 오류의 traceId)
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
