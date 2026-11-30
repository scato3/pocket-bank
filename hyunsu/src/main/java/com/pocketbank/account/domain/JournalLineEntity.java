package com.pocketbank.account.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import java.math.BigDecimal;

// 전표(JournalEntryEntity)를 통해서만 만든다. 줄 하나만 따로 저장하는 길을 열지 않는다
@Entity
@Table(name = "journal_lines")
class JournalLineEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "journal_entry_id", nullable = false, updatable = false)
    private JournalEntryEntity journalEntry;

    @Enumerated(EnumType.STRING)
    @Column(name = "ledger_account", nullable = false, updatable = false, length = 30)
    private LedgerAccount ledgerAccount;

    // 계좌 객체가 아니라 ID 만 둔다. 줄을 읽을 때 계좌까지 읽을 일이 없고, 원장이 계좌 엔티티 구조에 묶이지 않는다
    @Column(name = "account_id", updatable = false)
    private Long accountId;

    @Enumerated(EnumType.STRING)
    @Column(name = "side", nullable = false, updatable = false, length = 6)
    private Side side;

    @Column(name = "amount", nullable = false, updatable = false, precision = 19, scale = 0)
    private BigDecimal amount;

    protected JournalLineEntity() {}

    JournalLineEntity(
            JournalEntryEntity journalEntry,
            LedgerAccount ledgerAccount,
            Long accountId,
            Side side,
            BigDecimal amount) {
        this.journalEntry = journalEntry;
        this.ledgerAccount = ledgerAccount;
        this.accountId = accountId;
        this.side = side;
        this.amount = amount;
    }

    JournalEntryEntity getJournalEntry() {
        return journalEntry;
    }

    LedgerAccount getLedgerAccount() {
        return ledgerAccount;
    }

    Long getAccountId() {
        return accountId;
    }

    Side getSide() {
        return side;
    }

    BigDecimal getAmount() {
        return amount;
    }

    // 값을 추가하면 ledger_accounts 에 행을 넣는 마이그레이션도 함께 만든다 (JournalEntryRepositoryTest 가 둘을 비교한다)
    enum LedgerAccount {
        CASH,
        CUSTOMER_DEPOSIT
    }

    enum Side {
        DEBIT,
        CREDIT;

        Side opposite() {
            return switch (this) {
                case DEBIT -> CREDIT;
                case CREDIT -> DEBIT;
            };
        }
    }
}
