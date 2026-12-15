package com.pocketbank.account.api;

import com.pocketbank.account.AccountApi;
import com.pocketbank.account.AccountResult;
import com.pocketbank.account.AccountStatus;
import com.pocketbank.account.IdempotencyKey;
import com.pocketbank.account.TransactionPage;
import com.pocketbank.account.TransactionResult;
import com.pocketbank.shared.ApiResponse;
import com.pocketbank.shared.CustomerIdHeader;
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
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

// 계정계 내부 API. 채널계만 부른다. 아직 서비스 간 인증이 없어 포트를 밖에 열지 않는다(알려진 보안 구멍)
// 고객 id 헤더는 채널계가 토큰에서 꺼낸 값이다. 계좌 주인 확인은 AccountApi 가 한다
// 채널계가 이미 검증하지만 여기서도 같은 규칙으로 거부한다. 멱등키가 컬럼 길이를 넘으면 DB 오류(500)가 난다
@RestController
@RequestMapping("/internal/accounts")
class AccountController {

    private final AccountApi accountApi;

    AccountController(AccountApi accountApi) {
        this.accountApi = accountApi;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    ApiResponse<AccountResponse> open(
            @RequestHeader(CustomerIdHeader.NAME) UUID customerId,
            @RequestHeader(IdempotencyKeyHeader.NAME) @Pattern(regexp = IdempotencyKeyHeader.FORMAT)
                    String idempotencyKey,
            @Valid @RequestBody OpenAccountRequest request) {
        return ApiResponse.success(AccountResponse.from(
                accountApi.open(new IdempotencyKey(idempotencyKey), customerId, request.ownerName())));
    }

    // 개설 순서
    @GetMapping
    ApiResponse<AccountsResponse> accounts(@RequestHeader(CustomerIdHeader.NAME) UUID customerId) {
        return ApiResponse.success(new AccountsResponse(accountApi.accounts(customerId).stream()
                .map(AccountResponse::from)
                .toList()));
    }

    @PostMapping("/{accountNumber}/deposits")
    ApiResponse<TransactionResponse> deposit(
            @RequestHeader(CustomerIdHeader.NAME) UUID customerId,
            @RequestHeader(IdempotencyKeyHeader.NAME) @Pattern(regexp = IdempotencyKeyHeader.FORMAT)
                    String idempotencyKey,
            @PathVariable @ValidAccountNumber String accountNumber,
            @Valid @RequestBody AmountRequest request) {
        return ApiResponse.success(TransactionResponse.from(
                accountApi.deposit(customerId, new IdempotencyKey(idempotencyKey), accountNumber, request.amount())));
    }

    @PostMapping("/{accountNumber}/withdrawals")
    ApiResponse<TransactionResponse> withdraw(
            @RequestHeader(CustomerIdHeader.NAME) UUID customerId,
            @RequestHeader(IdempotencyKeyHeader.NAME) @Pattern(regexp = IdempotencyKeyHeader.FORMAT)
                    String idempotencyKey,
            @PathVariable @ValidAccountNumber String accountNumber,
            @Valid @RequestBody AmountRequest request) {
        return ApiResponse.success(TransactionResponse.from(
                accountApi.withdraw(customerId, new IdempotencyKey(idempotencyKey), accountNumber, request.amount())));
    }

    @PostMapping("/{accountNumber}/transfers")
    ApiResponse<TransactionResponse> transfer(
            @RequestHeader(CustomerIdHeader.NAME) UUID customerId,
            @RequestHeader(IdempotencyKeyHeader.NAME) @Pattern(regexp = IdempotencyKeyHeader.FORMAT)
                    String idempotencyKey,
            @PathVariable @ValidAccountNumber String accountNumber,
            @Valid @RequestBody TransferRequest request) {
        return ApiResponse.success(TransactionResponse.from(accountApi.transfer(
                customerId,
                new IdempotencyKey(idempotencyKey),
                accountNumber,
                request.toAccountNumber(),
                request.amount())));
    }

    @PostMapping("/{accountNumber}/suspend")
    ApiResponse<AccountResponse> suspend(
            @RequestHeader(CustomerIdHeader.NAME) UUID customerId,
            @PathVariable @ValidAccountNumber String accountNumber) {
        return ApiResponse.success(AccountResponse.from(accountApi.suspend(customerId, accountNumber)));
    }

    @PostMapping("/{accountNumber}/reactivate")
    ApiResponse<AccountResponse> reactivate(
            @RequestHeader(CustomerIdHeader.NAME) UUID customerId,
            @PathVariable @ValidAccountNumber String accountNumber) {
        return ApiResponse.success(AccountResponse.from(accountApi.reactivate(customerId, accountNumber)));
    }

    @PostMapping("/{accountNumber}/close")
    ApiResponse<AccountResponse> close(
            @RequestHeader(CustomerIdHeader.NAME) UUID customerId,
            @PathVariable @ValidAccountNumber String accountNumber) {
        return ApiResponse.success(AccountResponse.from(accountApi.close(customerId, accountNumber)));
    }

    @PostMapping("/{accountNumber}/transactions/{transactionId}/cancel")
    ApiResponse<TransactionResponse> cancel(
            @RequestHeader(CustomerIdHeader.NAME) UUID customerId,
            @RequestHeader(IdempotencyKeyHeader.NAME) @Pattern(regexp = IdempotencyKeyHeader.FORMAT)
                    String idempotencyKey,
            @PathVariable @ValidAccountNumber String accountNumber,
            @PathVariable UUID transactionId) {
        return ApiResponse.success(TransactionResponse.from(
                accountApi.cancel(customerId, new IdempotencyKey(idempotencyKey), accountNumber, transactionId)));
    }

    // 커서는 원장 줄 id(내부 id) 그대로다. 밖에 내보낼 때는 채널계가 암호화한다
    @GetMapping("/{accountNumber}/transactions")
    ApiResponse<TransactionsResponse> transactions(
            @RequestHeader(CustomerIdHeader.NAME) UUID customerId,
            @PathVariable @ValidAccountNumber String accountNumber,
            @RequestParam(required = false) Long cursor,
            @RequestParam(defaultValue = "20") @Min(1) @Max(TransactionPage.MAX_SIZE) int size) {
        return ApiResponse.success(
                TransactionsResponse.from(accountApi.transactions(customerId, accountNumber, cursor, size)));
    }

    record AccountsResponse(List<AccountResponse> accounts) {}

    // 빠진 값만 여기서 거부한다. 나머지 이름 규칙은 AccountEntity 한 곳에 있다
    record OpenAccountRequest(@NotNull String ownerName) {}

    // 빠진 값만 여기서 거부한다. 금액 규칙(양수·원 단위·최댓값)은 AccountEntity 한 곳에 있다
    record AmountRequest(@NotNull BigDecimal amount) {}

    record TransferRequest(
            @NotNull @ValidAccountNumber String toAccountNumber,
            @NotNull BigDecimal amount) {}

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

    record TransactionsResponse(List<Item> items, Long nextCursor) {

        static TransactionsResponse from(TransactionPage page) {
            return new TransactionsResponse(
                    page.items().stream()
                            .map(item -> new Item(
                                    item.transactionNumber(), Type.from(item.type()), item.amount(), item.postedAt()))
                            .toList(),
                    page.nextCursor());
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
