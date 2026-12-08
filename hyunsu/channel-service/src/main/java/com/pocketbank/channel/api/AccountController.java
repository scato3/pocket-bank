package com.pocketbank.channel.api;

import com.pocketbank.channel.client.AccountServiceClient;
import com.pocketbank.channel.client.InterbankServiceClient;
import com.pocketbank.shared.ApiResponse;
import com.pocketbank.shared.BusinessException;
import com.pocketbank.shared.ErrorCode;
import com.pocketbank.shared.IdempotencyKeyHeader;
import com.pocketbank.shared.ValidAccountNumber;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

// 계좌 공개 REST API. 요청을 검증하고 계정계(계좌·거래)와 대외계(타행 송금) 내부 API 에 넘긴다
// 아직 인증이 없어 계좌번호만 알면 누구나 거래·조회·정지·해지한다(알려진 보안 구멍)
// 응답 모양은 내부 API 와 같다. 채널계의 응답 타입으로 받아 다시 내보내 모르는 필드가 새지 않게 한다
@RestController
@RequestMapping("/api/accounts")
class AccountController {

    // 거래 내역 쪽 크기 상한. 계정계 내부 API 와 같은 값이어야 한다
    static final int MAX_PAGE_SIZE = 100;

    private static final ParameterizedTypeReference<ApiResponse<AccountResponse>> ACCOUNT =
            new ParameterizedTypeReference<>() {};
    private static final ParameterizedTypeReference<ApiResponse<TransactionResponse>> TRANSACTION =
            new ParameterizedTypeReference<>() {};
    private static final ParameterizedTypeReference<ApiResponse<InternalTransactions>> TRANSACTIONS =
            new ParameterizedTypeReference<>() {};
    private static final ParameterizedTypeReference<ApiResponse<InterbankTransferResponse>> INTERBANK_TRANSFER =
            new ParameterizedTypeReference<>() {};

    private final AccountServiceClient accountService;
    private final InterbankServiceClient interbankService;
    private final CursorCodec cursorCodec;

    AccountController(
            AccountServiceClient accountService, InterbankServiceClient interbankService, CursorCodec cursorCodec) {
        this.accountService = accountService;
        this.interbankService = interbankService;
        this.cursorCodec = cursorCodec;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    ApiResponse<AccountResponse> open(
            @RequestHeader(IdempotencyKeyHeader.NAME) @Pattern(regexp = IdempotencyKeyHeader.FORMAT)
                    String idempotencyKey,
            @Valid @RequestBody OpenAccountRequest request) {
        return ApiResponse.success(
                accountService.post(uri -> uri.path("/internal/accounts").build(), idempotencyKey, request, ACCOUNT));
    }

    @PostMapping("/{accountNumber}/deposits")
    ApiResponse<TransactionResponse> deposit(
            @RequestHeader(IdempotencyKeyHeader.NAME) @Pattern(regexp = IdempotencyKeyHeader.FORMAT)
                    String idempotencyKey,
            @PathVariable @ValidAccountNumber String accountNumber,
            @Valid @RequestBody AmountRequest request) {
        return ApiResponse.success(moneyMovement(accountNumber, "deposits", idempotencyKey, request));
    }

    @PostMapping("/{accountNumber}/withdrawals")
    ApiResponse<TransactionResponse> withdraw(
            @RequestHeader(IdempotencyKeyHeader.NAME) @Pattern(regexp = IdempotencyKeyHeader.FORMAT)
                    String idempotencyKey,
            @PathVariable @ValidAccountNumber String accountNumber,
            @Valid @RequestBody AmountRequest request) {
        return ApiResponse.success(moneyMovement(accountNumber, "withdrawals", idempotencyKey, request));
    }

    // 응답은 보내는 계좌의 결과다. 받는 사람의 이름·잔액은 보내는 사람에게 보여 주지 않는다
    @PostMapping("/{accountNumber}/transfers")
    ApiResponse<TransactionResponse> transfer(
            @RequestHeader(IdempotencyKeyHeader.NAME) @Pattern(regexp = IdempotencyKeyHeader.FORMAT)
                    String idempotencyKey,
            @PathVariable @ValidAccountNumber String accountNumber,
            @Valid @RequestBody TransferRequest request) {
        return ApiResponse.success(moneyMovement(accountNumber, "transfers", idempotencyKey, request));
    }

    // 성공 200, 결과를 아직 모르면 202(돈은 보류, 상태 조회로 확인), 상대 은행이 처리하지 못했으면 422(보류 해제)
    @PostMapping("/{accountNumber}/interbank-transfers")
    ResponseEntity<ApiResponse<InterbankTransferResponse>> interbankTransfer(
            @RequestHeader(IdempotencyKeyHeader.NAME) @Pattern(regexp = IdempotencyKeyHeader.FORMAT)
                    String idempotencyKey,
            @PathVariable @ValidAccountNumber String accountNumber,
            @Valid @RequestBody InterbankTransferRequest request) {
        InterbankTransferResponse result = interbankService.post(
                uri -> uri.path("/internal/accounts/{no}/interbank-transfers").build(accountNumber),
                idempotencyKey,
                request,
                INTERBANK_TRANSFER);
        if (result.status() == InterbankTransferResponse.Status.FAILED) {
            throw new BusinessException(ErrorCode.INTERBANK_TRANSFER_REJECTED);
        }
        HttpStatus status =
                result.status() == InterbankTransferResponse.Status.SUCCEEDED ? HttpStatus.OK : HttpStatus.ACCEPTED;
        return ResponseEntity.status(status).body(ApiResponse.success(result));
    }

    @GetMapping("/{accountNumber}/interbank-transfers/{transactionId}")
    ApiResponse<InterbankTransferResponse> interbankTransferStatus(
            @PathVariable @ValidAccountNumber String accountNumber, @PathVariable UUID transactionId) {
        return ApiResponse.success(interbankService.get(
                uri -> uri.path("/internal/accounts/{no}/interbank-transfers/{id}")
                        .build(accountNumber, transactionId),
                INTERBANK_TRANSFER));
    }

    @PostMapping("/{accountNumber}/suspend")
    ApiResponse<AccountResponse> suspend(@PathVariable @ValidAccountNumber String accountNumber) {
        return ApiResponse.success(statusChange(accountNumber, "suspend"));
    }

    @PostMapping("/{accountNumber}/reactivate")
    ApiResponse<AccountResponse> reactivate(@PathVariable @ValidAccountNumber String accountNumber) {
        return ApiResponse.success(statusChange(accountNumber, "reactivate"));
    }

    @PostMapping("/{accountNumber}/close")
    ApiResponse<AccountResponse> close(@PathVariable @ValidAccountNumber String accountNumber) {
        return ApiResponse.success(statusChange(accountNumber, "close"));
    }

    // 응답은 요청한 계좌의 결과다. 이체 취소에서 상대 계좌의 잔액은 보여 주지 않는다
    @PostMapping("/{accountNumber}/transactions/{transactionId}/cancel")
    ApiResponse<TransactionResponse> cancel(
            @RequestHeader(IdempotencyKeyHeader.NAME) @Pattern(regexp = IdempotencyKeyHeader.FORMAT)
                    String idempotencyKey,
            @PathVariable @ValidAccountNumber String accountNumber,
            @PathVariable UUID transactionId) {
        return ApiResponse.success(accountService.post(
                uri -> uri.path("/internal/accounts/{no}/transactions/{id}/cancel")
                        .build(accountNumber, transactionId),
                idempotencyKey,
                null,
                TRANSACTION));
    }

    // 계정계의 커서(원장 줄 id)를 암호화해 내보내고, 받은 커서는 풀어서 넘긴다
    @GetMapping("/{accountNumber}/transactions")
    ApiResponse<TransactionsResponse> transactions(
            @PathVariable @ValidAccountNumber String accountNumber,
            @RequestParam(required = false) String cursor,
            @RequestParam(defaultValue = "20") @Min(1) @Max(MAX_PAGE_SIZE) int size) {
        Long lineId = cursor == null ? null : cursorCodec.decode(accountNumber, cursor);
        InternalTransactions page = accountService.get(
                uri -> uri.path("/internal/accounts/{no}/transactions")
                        .queryParamIfPresent("cursor", Optional.ofNullable(lineId))
                        .queryParam("size", size)
                        .build(accountNumber),
                TRANSACTIONS);
        String nextCursor = page.nextCursor() == null ? null : cursorCodec.encode(accountNumber, page.nextCursor());
        return ApiResponse.success(new TransactionsResponse(page.items(), nextCursor));
    }

    private TransactionResponse moneyMovement(String accountNumber, String action, String idempotencyKey, Object body) {
        return accountService.post(
                uri -> uri.path("/internal/accounts/{no}/{action}").build(accountNumber, action),
                idempotencyKey,
                body,
                TRANSACTION);
    }

    private AccountResponse statusChange(String accountNumber, String action) {
        return accountService.post(
                uri -> uri.path("/internal/accounts/{no}/{action}").build(accountNumber, action), null, null, ACCOUNT);
    }

    // 빠진 값·형식만 여기서 거부한다. 업무 규칙(이름·금액)은 계정계가 본다
    record OpenAccountRequest(@NotNull String ownerName) {}

    record AmountRequest(@NotNull BigDecimal amount) {}

    record TransferRequest(
            @NotNull @ValidAccountNumber String toAccountNumber,
            @NotNull BigDecimal amount) {}

    record InterbankTransferRequest(
            @NotNull @Pattern(regexp = "[0-9]{3}") String toBankCode,
            @NotNull @ValidAccountNumber String toAccountNumber,
            @NotNull BigDecimal amount) {}

    // 송금 건의 상태만 싣는다. 잔액은 계좌 API 에서 본다(송금 쪽은 잔액을 모른다)
    record InterbankTransferResponse(UUID transactionId, Status status, BigDecimal amount, Instant requestedAt) {

        enum Status {
            REQUESTED,
            PENDING,
            SUCCEEDED,
            FAILED,
            UNKNOWN,
            MANUAL_REVIEW
        }
    }

    // 공개 API 의 enum 값이다. 내부 API 가 모르는 값을 보내면 읽지 못해 503 으로 답한다(새 값을 고객에게 흘리지 않는다)
    record AccountResponse(
            String accountNumber, String ownerName, BigDecimal balance, Status status, Instant openedAt) {

        enum Status {
            ACTIVE,
            SUSPENDED,
            CLOSED
        }
    }

    record TransactionResponse(
            UUID transactionId, UUID originalTransactionId, Instant postedAt, AccountResponse account) {}

    record TransactionsResponse(List<Item> items, String nextCursor) {

        record Item(UUID transactionId, Type type, BigDecimal amount, Instant postedAt) {}

        enum Type {
            DEPOSIT,
            WITHDRAWAL,
            TRANSFER_IN,
            TRANSFER_OUT,
            DEPOSIT_CANCELED,
            WITHDRAWAL_CANCELED,
            TRANSFER_IN_CANCELED,
            TRANSFER_OUT_CANCELED,
            INTERBANK_TRANSFER_OUT
        }
    }

    // 계정계 내부 응답. 커서는 원장 줄 id 그대로다
    record InternalTransactions(List<TransactionsResponse.Item> items, Long nextCursor) {}
}
