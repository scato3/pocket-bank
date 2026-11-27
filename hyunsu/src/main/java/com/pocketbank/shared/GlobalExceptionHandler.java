package com.pocketbank.shared;

import java.sql.SQLException;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

@RestControllerAdvice
class GlobalExceptionHandler extends ResponseEntityExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    // 예상한 실패라 INFO 로만 남긴다. ERROR 로 남기면 잔액 부족 같은 정상 거절이 장애 알림을 뒤덮는다
    // 없으면 아래 Exception 처리기로 떨어져 500 이 된다(테스트로 확인)
    @ExceptionHandler(BusinessException.class)
    ResponseEntity<Object> handleBusiness(BusinessException e) {
        log.info("business error code={}", e.errorCode());
        return json(e.errorCode().status(), ApiResponse.failure(e.errorCode()));
    }

    // 락 대기 상한(lock_timeout, 55P03)을 넘기면 CannotAcquireLockException 이 온다(AccountConcurrencyTest 가 확인)
    // 데드락(40P01)도 같은 예외로 온다(확인: 레슨 6 ② 재현, docs/changes/06-transfer-2.md). 클래스 이름이 같아 SQLState 로 둘을 구분한다
    // 서버 버그가 아니라 혼잡이라 ERROR 대신 WARN 이다. 예외 메시지에는 SQL 이 있어 응답·로그에 싣지 않는다
    @ExceptionHandler(PessimisticLockingFailureException.class)
    ResponseEntity<Object> handleLockConflict(PessimisticLockingFailureException e) {
        String sqlState = e.getMostSpecificCause() instanceof SQLException sql ? sql.getSQLState() : null;
        log.warn("lock conflict: {} sqlState={}", e.getClass().getSimpleName(), sqlState);
        ErrorCode code = ErrorCode.CONCURRENT_TRANSACTION;
        return json(code.status(), ApiResponse.failure(code));
    }

    // 처리기가 없으면 예외가 서블릿 밖으로 나가 Spring Boot 기본 오류 응답이 된다
    @ExceptionHandler(Exception.class)
    ResponseEntity<Object> handleUnexpected(Exception e) {
        return unexpected(e, ErrorCode.INTERNAL_ERROR.status(), new HttpHeaders());
    }

    // 요청 검증(400)·없는 경로(404)·지원하지 않는 메서드(405) 같은 Spring 기본 예외는 부모 클래스를 거쳐 여기로 온다
    // 상태 코드와 헤더(405 의 Allow 등)는 Spring 이 정한 값을 그대로 쓰고 본문만 바꾼다
    // Spring 이 만든 본문(ProblemDetail)은 버린다. detail·instance 에 요청 경로(계좌번호)가 실린다(테스트로 확인)
    @Override
    protected ResponseEntity<Object> handleExceptionInternal(
            Exception ex, Object body, HttpHeaders headers, HttpStatusCode statusCode, WebRequest request) {
        ResponseEntity<Object> response = super.handleExceptionInternal(ex, body, headers, statusCode, request);
        if (response == null) { // 응답이 이미 나갔다
            return null;
        }
        // 경로에 없는 @PathVariable, 응답 JSON 변환 실패처럼 Spring 이 5xx 로 정한 것도 서버 버그다
        if (statusCode.is5xxServerError()) {
            return unexpected(ex, statusCode, headers);
        }
        return json(statusCode, headers, ApiResponse.failure(toErrorCode(statusCode)));
    }

    // 응답에는 고정 문구만 싣는다. 예외 메시지에 SQL·내부 값이 들어 있을 수 있다
    // traceId 는 고객 문의 때 로그를 찾는 열쇠다. 지금은 오류마다 새로 만들고, 요청 전체를 잇는 추적 ID 는 레슨 10·24 에서 바꾼다
    private static ResponseEntity<Object> unexpected(Exception e, HttpStatusCode statusCode, HttpHeaders headers) {
        String traceId = UUID.randomUUID().toString();
        log.error("unexpected error traceId={}", traceId, e);
        return json(statusCode, headers, ApiResponse.failure(ErrorCode.INTERNAL_ERROR, Map.of("traceId", traceId)));
    }

    // Content-Type 을 정해 두지 않으면 Accept 에 맞춰 고르다가 실패한다
    // (확인: Accept: text/plain 이면 이 처리기가 실패해 원래 예외가 서블릿 밖으로 나갔다)
    private static ResponseEntity<Object> json(HttpStatusCode statusCode, HttpHeaders headers, Object body) {
        return ResponseEntity.status(statusCode)
                .headers(headers)
                .contentType(MediaType.APPLICATION_JSON)
                .body(body);
    }

    private static ResponseEntity<Object> json(HttpStatusCode statusCode, Object body) {
        return json(statusCode, new HttpHeaders(), body);
    }

    // 415·406 처럼 따로 코드를 두지 않은 4xx 는 HTTP 상태는 그대로 두고 code 만 묶는다
    private static ErrorCode toErrorCode(HttpStatusCode statusCode) {
        return switch (statusCode.value()) {
            case 404 -> ErrorCode.NOT_FOUND;
            case 405 -> ErrorCode.METHOD_NOT_ALLOWED;
            default -> ErrorCode.INVALID_REQUEST;
        };
    }
}
