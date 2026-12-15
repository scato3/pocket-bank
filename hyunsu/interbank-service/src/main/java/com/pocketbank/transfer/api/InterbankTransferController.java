package com.pocketbank.transfer.api;

import com.pocketbank.shared.ApiResponse;
import com.pocketbank.shared.CustomerIdHeader;
import com.pocketbank.shared.IdempotencyKeyHeader;
import com.pocketbank.shared.ValidAccountNumber;
import com.pocketbank.transfer.InterbankTransferFlow;
import com.pocketbank.transfer.InterbankTransferResult;
import com.pocketbank.transfer.InterbankTransferStatus;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

// 타행 송금 내부 API. 채널계만 부른다. 끝난 상태(FAILED 포함)도 200 으로 돌려주고, 고객에게 줄 HTTP 상태는 채널계가 정한다
@RestController
@RequestMapping("/internal/accounts/{accountNumber}/interbank-transfers")
class InterbankTransferController {

    private final InterbankTransferFlow flow;

    InterbankTransferController(InterbankTransferFlow flow) {
        this.flow = flow;
    }

    @PostMapping
    ApiResponse<InterbankTransferResponse> transfer(
            @RequestHeader(CustomerIdHeader.NAME) UUID customerId,
            @RequestHeader(IdempotencyKeyHeader.NAME) @Pattern(regexp = IdempotencyKeyHeader.FORMAT)
                    String idempotencyKey,
            @PathVariable @ValidAccountNumber String accountNumber,
            @Valid @RequestBody InterbankTransferRequest request) {
        return ApiResponse.success(InterbankTransferResponse.from(flow.transfer(
                idempotencyKey,
                customerId,
                accountNumber,
                request.toBankCode(),
                request.toAccountNumber(),
                request.amount())));
    }

    @GetMapping("/{transactionId}")
    ApiResponse<InterbankTransferResponse> find(
            @RequestHeader(CustomerIdHeader.NAME) UUID customerId,
            @PathVariable @ValidAccountNumber String accountNumber,
            @PathVariable UUID transactionId) {
        return ApiResponse.success(InterbankTransferResponse.from(flow.find(customerId, accountNumber, transactionId)));
    }

    // 은행 코드는 숫자 세 자리. 받는 계좌가 실제로 있는지는 상대 은행이 판단한다
    record InterbankTransferRequest(
            @NotNull @Pattern(regexp = "[0-9]{3}") String toBankCode,
            @NotNull @ValidAccountNumber String toAccountNumber,
            @NotNull BigDecimal amount) {}

    record InterbankTransferResponse(UUID transactionId, Status status, BigDecimal amount, Instant requestedAt) {

        static InterbankTransferResponse from(InterbankTransferResult result) {
            return new InterbankTransferResponse(
                    result.transactionId(), Status.from(result.status()), result.amount(), result.requestedAt());
        }

        enum Status {
            REQUESTED,
            PENDING,
            SUCCEEDED,
            FAILED,
            UNKNOWN,
            MANUAL_REVIEW;

            static Status from(InterbankTransferStatus status) {
                return switch (status) {
                    case REQUESTED -> REQUESTED;
                    case PENDING -> PENDING;
                    case SUCCEEDED -> SUCCEEDED;
                    case FAILED -> FAILED;
                    case UNKNOWN -> UNKNOWN;
                    case MANUAL_REVIEW -> MANUAL_REVIEW;
                };
            }
        }
    }
}
