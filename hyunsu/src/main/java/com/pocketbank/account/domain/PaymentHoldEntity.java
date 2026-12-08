package com.pocketbank.account.domain;

import com.pocketbank.account.HoldStatus;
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

// 보류 한 건. HELD → SETTLED(잔액 차감 + 전표) / RELEASED. SETTLED·RELEASED 는 끝이다
// 보류 번호는 호출한 쪽이 정한다(타행 송금이면 송금 건 번호). 같은 번호로 다시 와도 한 번만 묶는다
@Entity
@Table(name = "payment_holds")
class PaymentHoldEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "hold_id", nullable = false, updatable = false)
    private UUID holdId;

    @Column(name = "account_id", nullable = false, updatable = false)
    private Long accountId;

    @Column(name = "amount", nullable = false, updatable = false, precision = 19, scale = 0)
    private BigDecimal amount;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 20)
    private HoldStatus status;

    @Column(name = "held_at", nullable = false, updatable = false)
    private Instant heldAt;

    @Column(name = "completed_at")
    private Instant completedAt;

    @Column(name = "journal_entry_id")
    private Long journalEntryId;

    protected PaymentHoldEntity() {}

    // amount 는 계좌가 묶은 금액(AccountEntity.hold 의 반환값)이다
    static PaymentHoldEntity hold(UUID holdId, long accountId, BigDecimal amount, Instant heldAt) {
        PaymentHoldEntity hold = new PaymentHoldEntity();
        hold.holdId = holdId;
        hold.accountId = accountId;
        hold.amount = amount;
        hold.status = HoldStatus.HELD;
        hold.heldAt = heldAt.truncatedTo(ChronoUnit.MICROS); // 이유는 AccountEntity.open 과 같다
        return hold;
    }

    void settle(long journalEntryId, Instant completedAt) {
        this.status = HoldStatus.SETTLED;
        this.journalEntryId = journalEntryId;
        this.completedAt = completedAt.truncatedTo(ChronoUnit.MICROS);
    }

    void release(Instant completedAt) {
        this.status = HoldStatus.RELEASED;
        this.completedAt = completedAt.truncatedTo(ChronoUnit.MICROS);
    }

    UUID getHoldId() {
        return holdId;
    }

    Long getAccountId() {
        return accountId;
    }

    BigDecimal getAmount() {
        return amount;
    }

    HoldStatus getStatus() {
        return status;
    }
}
