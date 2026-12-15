package com.pocketbank.transfer;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

// 타행 송금 한 건. 송금 번호(public_id)는 상대 은행 요청 번호이자 계정계 보류 번호다
// REQUESTED → PENDING(보류됨, 보내는 중) / 삭제(보류 거절) / FAILED(보류 안 됨이 확인됨)
// PENDING → SUCCEEDED / FAILED / UNKNOWN / MANUAL_REVIEW, UNKNOWN → SUCCEEDED / FAILED / MANUAL_REVIEW,
// MANUAL_REVIEW → SUCCEEDED / FAILED. SUCCEEDED·FAILED 는 끝이다
// MANUAL_REVIEW: 조회를 계속해도 결과를 몰라 사람이 확인한다. 보류는 그대로고 조회도 계속해 결과가 나오면 닫는다
@Entity
@Table(name = "interbank_transfers")
class InterbankTransferEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "public_id", nullable = false, updatable = false)
    private UUID publicId;

    @Column(name = "idempotency_key", nullable = false, updatable = false)
    private String idempotencyKey;

    @Column(name = "request_hash", nullable = false, updatable = false, length = 64)
    private String requestHash;

    @Column(name = "customer_id", updatable = false)
    private UUID customerId;

    @Column(name = "from_account_number", nullable = false, updatable = false, length = 20)
    private String fromAccountNumber;

    @Column(name = "to_bank_code", nullable = false, updatable = false, length = 3)
    private String toBankCode;

    @Column(name = "to_account_number", nullable = false, updatable = false, length = 20)
    private String toAccountNumber;

    @Column(name = "amount", precision = 19, scale = 0)
    private BigDecimal amount;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 20)
    private InterbankTransferStatus status;

    @Column(name = "requested_at", nullable = false, updatable = false)
    private Instant requestedAt;

    @Column(name = "completed_at")
    private Instant completedAt;

    protected InterbankTransferEntity() {}

    boolean isCompleted() {
        return status == InterbankTransferStatus.SUCCEEDED || status == InterbankTransferStatus.FAILED;
    }

    // 보류가 됐다. 금액은 계정계가 원 단위로 정한 값이다
    boolean markPending(BigDecimal heldAmount) {
        if (status != InterbankTransferStatus.REQUESTED) {
            return false;
        }
        this.amount = heldAmount;
        this.status = InterbankTransferStatus.PENDING;
        return true;
    }

    void succeed(Instant now) {
        this.status = InterbankTransferStatus.SUCCEEDED;
        this.completedAt = now.truncatedTo(ChronoUnit.MICROS);
    }

    void fail(Instant now) {
        this.status = InterbankTransferStatus.FAILED;
        this.completedAt = now.truncatedTo(ChronoUnit.MICROS);
    }

    // 이미 수동 확인으로 넘긴 송금은 되돌리지 않는다
    void markUnknown() {
        if (status == InterbankTransferStatus.PENDING) {
            this.status = InterbankTransferStatus.UNKNOWN;
        }
    }

    // 처음 넘길 때만 true. 알림을 한 번만 보낸다. 끝난 송금은 넘기지 않는다
    boolean markManualReview() {
        if (isCompleted() || status == InterbankTransferStatus.MANUAL_REVIEW) {
            return false;
        }
        this.status = InterbankTransferStatus.MANUAL_REVIEW;
        return true;
    }

    InterbankTransferResult toResult() {
        return new InterbankTransferResult(publicId, status, amount, requestedAt);
    }

    UUID getCustomerId() {
        return customerId;
    }

    UUID getPublicId() {
        return publicId;
    }

    String getRequestHash() {
        return requestHash;
    }

    String getFromAccountNumber() {
        return fromAccountNumber;
    }

    InterbankTransferStatus getStatus() {
        return status;
    }

    Instant getRequestedAt() {
        return requestedAt;
    }
}
