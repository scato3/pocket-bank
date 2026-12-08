package com.pocketbank.account.domain;

import com.pocketbank.account.InterbankTransferStatus;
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

// 타행 송금 한 건. 보류한 금액과 상대 은행 결과를 잇는다
// PENDING → SUCCEEDED / FAILED / UNKNOWN / MANUAL_REVIEW, UNKNOWN → SUCCEEDED / FAILED / MANUAL_REVIEW,
// MANUAL_REVIEW → SUCCEEDED / FAILED. SUCCEEDED·FAILED 는 끝이다
// MANUAL_REVIEW: 조회를 계속해도 결과를 몰라 사람이 확인한다. 보류는 그대로고 조회도 계속해 결과가 나오면 닫는다
@Entity
@Table(name = "interbank_transfers")
class InterbankTransferEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    // 상대 은행에 보내는 요청 번호이기도 하다. 다시 보내도 같은 번호라 상대가 한 번만 처리한다
    @Column(name = "public_id", nullable = false, updatable = false)
    private UUID publicId;

    @Column(name = "account_id", nullable = false, updatable = false)
    private Long accountId;

    @Column(name = "to_bank_code", nullable = false, updatable = false, length = 3)
    private String toBankCode;

    @Column(name = "to_account_number", nullable = false, updatable = false, length = 20)
    private String toAccountNumber;

    @Column(name = "amount", nullable = false, updatable = false, precision = 19, scale = 0)
    private BigDecimal amount;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 20)
    private InterbankTransferStatus status;

    @Column(name = "requested_at", nullable = false, updatable = false)
    private Instant requestedAt;

    @Column(name = "completed_at")
    private Instant completedAt;

    @Column(name = "journal_entry_id")
    private Long journalEntryId;

    protected InterbankTransferEntity() {}

    // amount 는 계좌가 보류한 금액(AccountEntity.hold 의 반환값)이다
    static InterbankTransferEntity request(
            long accountId, String toBankCode, String toAccountNumber, BigDecimal amount, Instant requestedAt) {
        InterbankTransferEntity transfer = new InterbankTransferEntity();
        transfer.publicId = UUID.randomUUID();
        transfer.accountId = accountId;
        transfer.toBankCode = toBankCode;
        transfer.toAccountNumber = toAccountNumber;
        transfer.amount = amount;
        transfer.status = InterbankTransferStatus.PENDING;
        transfer.requestedAt = requestedAt.truncatedTo(ChronoUnit.MICROS); // 이유는 AccountEntity.open 과 같다
        return transfer;
    }

    boolean isCompleted() {
        return status == InterbankTransferStatus.SUCCEEDED || status == InterbankTransferStatus.FAILED;
    }

    // 호출하는 쪽이 이 행을 잠그고 isCompleted() 를 먼저 본다
    void succeed(long journalEntryId, Instant completedAt) {
        this.status = InterbankTransferStatus.SUCCEEDED;
        this.journalEntryId = journalEntryId;
        this.completedAt = completedAt.truncatedTo(ChronoUnit.MICROS);
    }

    void fail(Instant completedAt) {
        this.status = InterbankTransferStatus.FAILED;
        this.completedAt = completedAt.truncatedTo(ChronoUnit.MICROS);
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

    UUID getPublicId() {
        return publicId;
    }

    Long getAccountId() {
        return accountId;
    }

    BigDecimal getAmount() {
        return amount;
    }

    InterbankTransferStatus getStatus() {
        return status;
    }

    Instant getRequestedAt() {
        return requestedAt;
    }
}
