package com.pocketbank.account.domain;

import com.pocketbank.account.domain.JournalLineEntity.LedgerAccount;
import com.pocketbank.account.domain.JournalLineEntity.Side;
import jakarta.persistence.CascadeType;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.OneToMany;
import jakarta.persistence.OrderBy;
import jakarta.persistence.Table;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;

// 원장은 추가만 한다: 만든 뒤 바꾸는 메서드를 두지 않는다. 취소도 반대 방향의 새 전표로 남긴다
@Entity
@Table(name = "journal_entries")
class JournalEntryEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Enumerated(EnumType.STRING)
    @Column(name = "entry_type", nullable = false, updatable = false, length = 20)
    private EntryType entryType;

    @Column(name = "posted_at", nullable = false, updatable = false)
    private Instant postedAt;

    // PERSIST 만 건다. ALL 에 들어 있는 REMOVE 는 전표를 지울 때 줄까지 지운다(원장은 지우지 않는다)
    // 순서를 정하지 않으면 DB 는 디스크에 놓인 순서로 돌려준다(id 와 다를 수 있다. JournalEntryRepositoryTest 가 확인)
    @OneToMany(mappedBy = "journalEntry", cascade = CascadeType.PERSIST)
    @OrderBy("id")
    private List<JournalLineEntity> lines = new ArrayList<>();

    protected JournalEntryEntity() {}

    // 고객이 맡긴 돈은 은행이 돌려줘야 할 부채라 대변 고객예금, 들어온 현금은 자산이라 차변
    static JournalEntryEntity deposit(long accountId, BigDecimal amount, Instant postedAt) {
        return of(
                EntryType.DEPOSIT,
                postedAt,
                List.of(
                        new Line(LedgerAccount.CASH, null, Side.DEBIT, amount),
                        new Line(LedgerAccount.CUSTOMER_DEPOSIT, accountId, Side.CREDIT, amount)));
    }

    // 입금의 반대 방향: 은행이 돌려줄 부채(고객예금)가 줄어 차변, 나간 현금은 자산 감소라 대변
    static JournalEntryEntity withdrawal(long accountId, BigDecimal amount, Instant postedAt) {
        return of(
                EntryType.WITHDRAWAL,
                postedAt,
                List.of(
                        new Line(LedgerAccount.CUSTOMER_DEPOSIT, accountId, Side.DEBIT, amount),
                        new Line(LedgerAccount.CASH, null, Side.CREDIT, amount)));
    }

    // 은행 안에서 돈이 옮겨 갈 뿐이라 현금 줄이 없다. 보내는 고객예금(부채)이 줄어 차변, 받는 고객예금이 늘어 대변
    static JournalEntryEntity transfer(long fromAccountId, long toAccountId, BigDecimal amount, Instant postedAt) {
        // 같은 계좌면 차대는 맞지만 아무 일도 없는 전표가 남는다. 서버 불변식이라 IllegalArgumentException 이다
        if (fromAccountId == toAccountId) {
            throw new IllegalArgumentException("transfer accounts must differ");
        }
        return of(
                EntryType.TRANSFER,
                postedAt,
                List.of(
                        new Line(LedgerAccount.CUSTOMER_DEPOSIT, fromAccountId, Side.DEBIT, amount),
                        new Line(LedgerAccount.CUSTOMER_DEPOSIT, toAccountId, Side.CREDIT, amount)));
    }

    // 전표 종류마다 이름 있는 팩토리(deposit 등)가 이 메서드로 줄을 조합한다
    static JournalEntryEntity of(EntryType entryType, Instant postedAt, List<Line> lines) {
        if (entryType == null) {
            throw new IllegalArgumentException("entryType must not be null");
        }
        if (postedAt == null) {
            throw new IllegalArgumentException("postedAt must not be null");
        }
        requireBalanced(lines);
        JournalEntryEntity entry = new JournalEntryEntity();
        entry.entryType = entryType;
        entry.postedAt = postedAt.truncatedTo(ChronoUnit.MICROS); // 이유는 AccountEntity.open 과 같다
        for (Line line : lines) {
            entry.lines.add(
                    new JournalLineEntity(entry, line.ledgerAccount(), line.accountId(), line.side(), line.amount()));
        }
        return entry;
    }

    // V4 트리거도 커밋 때 같은 규칙을 본다. 여기서 먼저 막아 잘못된 전표가 DB 까지 가지 않게 한다
    // 줄마다 금액이 양수이므로(Line 이 검사) 차변 합계 = 대변 합계면 차변·대변 줄이 각각 하나 이상 있다
    private static void requireBalanced(List<Line> lines) {
        if (lines == null || lines.isEmpty()) {
            throw new IllegalArgumentException("journal entry must have lines");
        }
        BigDecimal debit = BigDecimal.ZERO;
        BigDecimal credit = BigDecimal.ZERO;
        for (Line line : lines) {
            if (line == null) {
                throw new IllegalArgumentException("journal line must not be null");
            }
            if (line.side() == Side.DEBIT) {
                debit = debit.add(line.amount());
            } else {
                credit = credit.add(line.amount());
            }
        }
        if (debit.compareTo(credit) != 0) {
            throw new IllegalArgumentException("journal entry is not balanced");
        }
    }

    Long getId() {
        return id;
    }

    EntryType getEntryType() {
        return entryType;
    }

    Instant getPostedAt() {
        return postedAt;
    }

    List<JournalLineEntity> getLines() {
        return List.copyOf(lines);
    }

    // 값을 추가하면 ck_journal_entries_entry_type(마지막 정의는 V7)도 새 마이그레이션으로 함께 바꾼다. 안 바꾸면 저장할 때 DB 가 거부한다
    enum EntryType {
        DEPOSIT,
        WITHDRAWAL,
        TRANSFER
    }

    // 저장 전의 분개 줄 한 칸. V3 의 줄 단위 CHECK 와 같은 규칙을 만들 때 확인해 flush 때 DB 예외가 되기 전에 막는다
    record Line(LedgerAccount ledgerAccount, Long accountId, Side side, BigDecimal amount) {

        Line {
            if (ledgerAccount == null || side == null) {
                throw new IllegalArgumentException("ledgerAccount and side must not be null");
            }
            if ((ledgerAccount == LedgerAccount.CUSTOMER_DEPOSIT) != (accountId != null)) {
                throw new IllegalArgumentException("only customer deposit lines must have an account");
            }
            if (amount == null || amount.signum() <= 0) {
                throw new IllegalArgumentException("line amount must be positive");
            }
            // 소수는 DB 가 반올림해 저장한다(AccountEntity.requireWholeWon 참고). 차대가 맞아도 다른 금액이 남는다
            if (amount.stripTrailingZeros().scale() > 0) {
                throw new IllegalArgumentException("line amount must be a whole number of won");
            }
        }
    }
}
