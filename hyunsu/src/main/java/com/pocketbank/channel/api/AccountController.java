package com.pocketbank.channel.api;

import com.pocketbank.account.AccountApi;
import com.pocketbank.account.AccountResult;
import com.pocketbank.account.AccountStatus;
import com.pocketbank.account.IdempotencyKey;
import com.pocketbank.account.InterbankTransferResult;
import com.pocketbank.account.InterbankTransferStatus;
import com.pocketbank.account.TransactionPage;
import com.pocketbank.account.TransactionResult;
import com.pocketbank.shared.ApiResponse;
import com.pocketbank.shared.BusinessException;
import com.pocketbank.shared.ErrorCode;
import com.pocketbank.transfer.InterbankTransferFlow;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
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

// 계좌 REST API. 아직 인증이 없어 계좌번호만 알면 누구나 거래·조회·정지·해지한다(알려진 보안 구멍)
@RestController
@RequestMapping("/api/accounts")
class AccountController {

    // 돈이 움직이는 요청의 멱등키 헤더. 255 는 저장 컬럼 길이와 같아야 한다. 따옴표로 감싼 값은 받지 않는다
    static final String IDEMPOTENCY_KEY = "Idempotency-Key";
    static final String IDEMPOTENCY_KEY_FORMAT = "[A-Za-z0-9_-]{1,255}";

    private final AccountApi accountApi;
    private final InterbankTransferFlow interbankTransferFlow;
    private final CursorCodec cursorCodec;

    AccountController(AccountApi accountApi, InterbankTransferFlow interbankTransferFlow, CursorCodec cursorCodec) {
        this.accountApi = accountApi;
        this.interbankTransferFlow = interbankTransferFlow;
        this.cursorCodec = cursorCodec;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    ApiResponse<AccountResponse> open(@Valid @RequestBody OpenAccountRequest request) {
        return ApiResponse.success(AccountResponse.from(accountApi.open(request.ownerName())));
    }

    @PostMapping("/{accountNumber}/deposits")
    ApiResponse<TransactionResponse> deposit(
            @RequestHeader(IDEMPOTENCY_KEY) @Pattern(regexp = IDEMPOTENCY_KEY_FORMAT) String idempotencyKey,
            @PathVariable @ValidAccountNumber String accountNumber,
            @Valid @RequestBody DepositRequest request) {
        return ApiResponse.success(TransactionResponse.from(
                accountApi.deposit(new IdempotencyKey(idempotencyKey), accountNumber, request.amount())));
    }

    @PostMapping("/{accountNumber}/withdrawals")
    ApiResponse<TransactionResponse> withdraw(
            @RequestHeader(IDEMPOTENCY_KEY) @Pattern(regexp = IDEMPOTENCY_KEY_FORMAT) String idempotencyKey,
            @PathVariable @ValidAccountNumber String accountNumber,
            @Valid @RequestBody WithdrawalRequest request) {
        return ApiResponse.success(TransactionResponse.from(
                accountApi.withdraw(new IdempotencyKey(idempotencyKey), accountNumber, request.amount())));
    }

    // 응답은 보내는 계좌의 결과다. 받는 사람의 이름·잔액은 보내는 사람에게 보여 주지 않는다
    @PostMapping("/{accountNumber}/transfers")
    ApiResponse<TransactionResponse> transfer(
            @RequestHeader(IDEMPOTENCY_KEY) @Pattern(regexp = IDEMPOTENCY_KEY_FORMAT) String idempotencyKey,
            @PathVariable @ValidAccountNumber String accountNumber,
            @Valid @RequestBody TransferRequest request) {
        return ApiResponse.success(TransactionResponse.from(accountApi.transfer(
                new IdempotencyKey(idempotencyKey), accountNumber, request.toAccountNumber(), request.amount())));
    }

    // 성공 200, 결과를 아직 모르면 202(돈은 보류, 상태 조회로 확인), 상대 은행이 처리하지 못했으면 422(보류 해제)
    @PostMapping("/{accountNumber}/interbank-transfers")
    ResponseEntity<ApiResponse<InterbankTransferResponse>> interbankTransfer(
            @RequestHeader(IDEMPOTENCY_KEY) @Pattern(regexp = IDEMPOTENCY_KEY_FORMAT) String idempotencyKey,
            @PathVariable @ValidAccountNumber String accountNumber,
            @Valid @RequestBody InterbankTransferRequest request) {
        InterbankTransferResult result = interbankTransferFlow.transfer(
                new IdempotencyKey(idempotencyKey),
                accountNumber,
                request.toBankCode(),
                request.toAccountNumber(),
                request.amount());
        if (result.status() == InterbankTransferStatus.FAILED) {
            throw new BusinessException(ErrorCode.INTERBANK_TRANSFER_REJECTED);
        }
        HttpStatus status = result.status() == InterbankTransferStatus.SUCCEEDED ? HttpStatus.OK : HttpStatus.ACCEPTED;
        return ResponseEntity.status(status).body(ApiResponse.success(InterbankTransferResponse.from(result)));
    }

    @GetMapping("/{accountNumber}/interbank-transfers/{transactionId}")
    ApiResponse<InterbankTransferResponse> interbankTransferStatus(
            @PathVariable @ValidAccountNumber String accountNumber, @PathVariable UUID transactionId) {
        return ApiResponse.success(
                InterbankTransferResponse.from(accountApi.interbankTransfer(accountNumber, transactionId)));
    }

    @PostMapping("/{accountNumber}/suspend")
    ApiResponse<AccountResponse> suspend(@PathVariable @ValidAccountNumber String accountNumber) {
        return ApiResponse.success(AccountResponse.from(accountApi.suspend(accountNumber)));
    }

    @PostMapping("/{accountNumber}/reactivate")
    ApiResponse<AccountResponse> reactivate(@PathVariable @ValidAccountNumber String accountNumber) {
        return ApiResponse.success(AccountResponse.from(accountApi.reactivate(accountNumber)));
    }

    @PostMapping("/{accountNumber}/close")
    ApiResponse<AccountResponse> close(@PathVariable @ValidAccountNumber String accountNumber) {
        return ApiResponse.success(AccountResponse.from(accountApi.close(accountNumber)));
    }

    // 응답은 요청한 계좌의 결과다. 이체 취소에서 상대 계좌의 잔액은 보여 주지 않는다
    @PostMapping("/{accountNumber}/transactions/{transactionId}/cancel")
    ApiResponse<TransactionResponse> cancel(
            @RequestHeader(IDEMPOTENCY_KEY) @Pattern(regexp = IDEMPOTENCY_KEY_FORMAT) String idempotencyKey,
            @PathVariable @ValidAccountNumber String accountNumber,
            @PathVariable UUID transactionId) {
        return ApiResponse.success(TransactionResponse.from(
                accountApi.cancel(new IdempotencyKey(idempotencyKey), accountNumber, transactionId)));
    }

    @GetMapping("/{accountNumber}/transactions")
    ApiResponse<TransactionsResponse> transactions(
            @PathVariable @ValidAccountNumber String accountNumber,
            @RequestParam(required = false) String cursor,
            @RequestParam(defaultValue = "20") @Min(1) @Max(TransactionPage.MAX_SIZE) int size) {
        Long lineId = cursor == null ? null : cursorCodec.decode(accountNumber, cursor);
        TransactionPage page = accountApi.transactions(accountNumber, lineId, size);
        String nextCursor = page.nextCursor() == null ? null : cursorCodec.encode(accountNumber, page.nextCursor());
        return ApiResponse.success(TransactionsResponse.from(page, nextCursor));
    }

    // 빠진 값만 여기서 거부한다. 나머지 이름 규칙은 AccountEntity 한 곳에 있다
    record OpenAccountRequest(@NotNull String ownerName) {}

    // 빠진 값만 여기서 거부한다. 금액 규칙(양수·원 단위·최댓값)은 AccountEntity 한 곳에 있다
    record DepositRequest(@NotNull BigDecimal amount) {}

    record WithdrawalRequest(@NotNull BigDecimal amount) {}

    record TransferRequest(
            @NotNull @ValidAccountNumber String toAccountNumber,
            @NotNull BigDecimal amount) {}

    // 은행 코드는 숫자 세 자리. 받는 계좌가 실제로 있는지는 상대 은행이 판단한다
    record InterbankTransferRequest(
            @NotNull @Pattern(regexp = "[0-9]{3}") String toBankCode,
            @NotNull @ValidAccountNumber String toAccountNumber,
            @NotNull BigDecimal amount) {}

    record InterbankTransferResponse(
            UUID transactionId,
            Status status,
            BigDecimal amount,
            Instant requestedAt,
            BigDecimal balance,
            BigDecimal availableBalance) {

        static InterbankTransferResponse from(InterbankTransferResult result) {
            return new InterbankTransferResponse(
                    result.transactionId(),
                    Status.from(result.status()),
                    result.amount(),
                    result.requestedAt(),
                    result.balance(),
                    result.availableBalance());
        }

        enum Status {
            PENDING,
            SUCCEEDED,
            FAILED,
            UNKNOWN,
            MANUAL_REVIEW;

            static Status from(InterbankTransferStatus status) {
                return switch (status) {
                    case PENDING -> PENDING;
                    case SUCCEEDED -> SUCCEEDED;
                    case FAILED -> FAILED;
                    case UNKNOWN -> UNKNOWN;
                    case MANUAL_REVIEW -> MANUAL_REVIEW;
                };
            }
        }
    }

    // API 전용 enum 을 둔다. 계정계 enum 을 그대로 실으면 상수 이름을 바꿀 때 JSON 값이 함께 바뀐다
    record AccountResponse(
            String accountNumber, String ownerName, BigDecimal balance, Status status, Instant openedAt) {

        static AccountResponse from(AccountResult result) {
            return new AccountResponse(
                    result.accountNumber(),
                    result.ownerName(),
                    result.balance(),
                    Status.from(result.status()),
                    result.openedAt());
        }

        enum Status {
            ACTIVE,
            SUSPENDED,
            CLOSED;

            static Status from(AccountStatus status) {
                return switch (status) {
                    case ACTIVE -> ACTIVE;
                    case SUSPENDED -> SUSPENDED;
                    case CLOSED -> CLOSED;
                };
            }
        }
    }

    // 돈이 움직인 거래의 응답. originalTransactionId 는 취소일 때만 있다
    record TransactionResponse(
            UUID transactionId, UUID originalTransactionId, Instant postedAt, AccountResponse account) {

        static TransactionResponse from(TransactionResult result) {
            return new TransactionResponse(
                    result.transactionId(),
                    result.originalTransactionId(),
                    result.postedAt(),
                    AccountResponse.from(result.account()));
        }
    }

    record TransactionsResponse(List<Item> items, String nextCursor) {

        static TransactionsResponse from(TransactionPage page, String nextCursor) {
            return new TransactionsResponse(
                    page.items().stream()
                            .map(item -> new Item(
                                    item.transactionNumber(), Type.from(item.type()), item.amount(), item.postedAt()))
                            .toList(),
                    nextCursor);
        }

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
            INTERBANK_TRANSFER_OUT;

            static Type from(TransactionPage.Type type) {
                return switch (type) {
                    case DEPOSIT -> DEPOSIT;
                    case WITHDRAWAL -> WITHDRAWAL;
                    case TRANSFER_IN -> TRANSFER_IN;
                    case TRANSFER_OUT -> TRANSFER_OUT;
                    case DEPOSIT_CANCELED -> DEPOSIT_CANCELED;
                    case WITHDRAWAL_CANCELED -> WITHDRAWAL_CANCELED;
                    case TRANSFER_IN_CANCELED -> TRANSFER_IN_CANCELED;
                    case TRANSFER_OUT_CANCELED -> TRANSFER_OUT_CANCELED;
                    case INTERBANK_TRANSFER_OUT -> INTERBANK_TRANSFER_OUT;
                };
            }
        }
    }
}
