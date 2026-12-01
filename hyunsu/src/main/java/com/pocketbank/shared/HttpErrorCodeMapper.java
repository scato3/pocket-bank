package com.pocketbank.shared;

import org.springframework.http.HttpStatusCode;

// 따로 오류 코드를 정하지 않은 HTTP 상태를 code 로 옮긴다. 스프링 MVC 기본 예외(GlobalExceptionHandler)와
// Tomcat 이 먼저 거절한 요청(JsonErrorReportValve)이 같은 정책을 쓴다. 두 곳이 따로 정하면 같은 404 가 다른 code 가 된다
// 415·406 처럼 코드를 두지 않은 4xx 는 HTTP 상태는 그대로 두고 code 만 묶는다
final class HttpErrorCodeMapper {

    private HttpErrorCodeMapper() {}

    static ErrorCode toErrorCode(HttpStatusCode statusCode) {
        if (statusCode.is5xxServerError()) {
            return ErrorCode.INTERNAL_ERROR;
        }
        return switch (statusCode.value()) {
            case 404 -> ErrorCode.NOT_FOUND;
            case 405 -> ErrorCode.METHOD_NOT_ALLOWED;
            default -> ErrorCode.INVALID_REQUEST;
        };
    }
}
