package com.pocketbank.account.domain;

import com.pocketbank.account.domain.JournalLineEntity.LedgerAccount;
import com.pocketbank.account.domain.JournalLineEntity.Side;
import com.pocketbank.shared.BusinessException;
import com.pocketbank.shared.ErrorCode;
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
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

// 원장 전표. 추가만 한다. 만든 뒤 바꾸는 건 취소 표시(status)뿐이고, 취소는 차대를 뒤집은 새 전표(역분개)로 남긴다
@Entity
@Table(name = "journal_entries")
class JournalEntryEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    // 밖에 내보내는 거래번호. 앱이 만든다. 빠뜨리면 Hibernate 가 null 을 넣어 DB 기본값이 쓰이지 않는다
    // 무작위(v4)다. 시각이 담긴 v7 은 번호만으로 거래 시각이 드러난다
    @Column(name = "public_id", nullable = false, updatable = false)
    private UUID publicId;

    @Enumerated(EnumType.STRING)
    @Column(name = "entry_type", nullable = false, updatable = false, length = 20)
    private EntryType entryType;

    @Column(name = "posted_at", nullable = false, updatable = false)
    private Instant postedAt;

    // 어느 영업일 장부에 들어가는가. 거래 시각의 달력 날짜와 다르다(휴일 거래는 다음 영업일)
    @Column(name = "accounting_date", nullable = false, updatable = false)
    private LocalDate accountingDate;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 20)
    private Status status;

    // 역분개 전표가 뒤집은 원전표 id
    // updatable = false 를 빼면 취소 UPDATE 에 이 컬럼이 섞여, status 만 UPDATE 할 수 있는 앱 계정으로는 권한 오류가 난다
    @Column(name = "reversal_of", updatable = false)
    private Long reversalOf;

    // PERSIST 만 건다. ALL 에 들어 있는 REMOVE 는 전표를 지울 때 줄까지 지운다(원장은 지우지 않는다)
    @OneToMany(mappedBy = "journalEntry", cascade = CascadeType.PERSIST)
    @OrderBy("id")
    private List<JournalLineEntity> lines = new ArrayList<>();

    protected JournalEntryEntity() {}

    // 고객이 맡긴 돈은 은행이 돌려줘야 할 부채라 대변 고객예금, 들어온 현금은 자산이라 차변
    static JournalEntryEntity deposit(long accountId, BigDecimal amount, Instant postedAt, LocalDate accountingDate) {
        return of(
                EntryType.DEPOSIT,
                postedAt,
                accountingDate,
                List.of(
                        new Line(LedgerAccount.CASH, null, Side.DEBIT, amount),
                        new Line(LedgerAccount.CUSTOMER_DEPOSIT, accountId, Side.CREDIT, amount)));
    }

    // 입금의 반대 방향: 은행이 돌려줄 부채(고객예금)가 줄어 차변, 나간 현금은 자산 감소라 대변
    static JournalEntryEntity withdrawal(
            long accountId, BigDecimal amount, Instant postedAt, LocalDate accountingDate) {
        return of(
                EntryType.WITHDRAWAL,
                postedAt,
                accountingDate,
                List.of(
                        new Line(LedgerAccount.CUSTOMER_DEPOSIT, accountId, Side.DEBIT, amount),
                        new Line(LedgerAccount.CASH, null, Side.CREDIT, amount)));
    }

    // 은행 안에서 돈이 옮겨 갈 뿐이라 현금 줄이 없다. 보내는 고객예금(부채)이 줄어 차변, 받는 고객예금이 늘어 대변
    static JournalEntryEntity transfer(
            long fromAccountId, long toAccountId, BigDecimal amount, Instant postedAt, LocalDate accountingDate) {
        // 같은 계좌면 차대는 맞지만 아무 일도 없는 전표가 남는다
        if (fromAccountId == toAccountId) {
            throw new IllegalArgumentException("transfer accounts must differ");
        }
        return of(
                EntryType.TRANSFER,
                postedAt,
                accountingDate,
                List.of(
                        new Line(LedgerAccount.CUSTOMER_DEPOSIT, fromAccountId, Side.DEBIT, amount),
                        new Line(LedgerAccount.CUSTOMER_DEPOSIT, toAccountId, Side.CREDIT, amount)));
    }

    // 역분개는 reverse() 로만 만든다. 여기서 만들면 원전표 번호가 없어 ck_journal_entries_reversal_of 에 걸린다
    static JournalEntryEntity of(EntryType entryType, Instant postedAt, LocalDate accountingDate, List<Line> lines) {
        if (entryType == EntryType.REVERSAL) {
            throw new IllegalArgumentException("reversal entries are created by reverse()");
        }
        return create(entryType, postedAt, accountingDate, lines);
    }

    private static JournalEntryEntity create(
            EntryType entryType, Instant postedAt, LocalDate accountingDate, List<Line> lines) {
        if (entryType == null) {
            throw new IllegalArgumentException("entryType must not be null");
        }
        if (postedAt == null) {
            throw new IllegalArgumentException("postedAt must not be null");
        }
        if (accountingDate == null) {
            throw new IllegalArgumentException("accountingDate must not be null");
        }
        requireBalanced(lines);
        JournalEntryEntity entry = new JournalEntryEntity();
        entry.entryType = entryType;
        entry.postedAt = postedAt.truncatedTo(ChronoUnit.MICROS); // 이유는 AccountEntity.open 과 같다
        entry.accountingDate = accountingDate;
        entry.status = Status.POSTED;
        entry.publicId = UUID.randomUUID();
        for (Line line : lines) {
            entry.lines.add(
                    new JournalLineEntity(entry, line.ledgerAccount(), line.accountId(), line.side(), line.amount()));
        }
        return entry;
    }

    // DB 트리거도 커밋 때 같은 규칙(차변 합계 = 대변 합계)을 본다. 여기서 먼저 막는다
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

    // 이 전표를 취소됨으로 바꾸고 차대를 뒤집은 역분개 전표(전액)를 돌려준다
    // 동시 취소는 호출하는 쪽이 원전표를 잠그고 부른다. 놓쳐도 reversal_of UNIQUE 가 두 번째 역분개를 막는다
    // 역분개는 취소한 날의 영업일 장부에 들어간다(원거래의 회계일이 아니다)
    JournalEntryEntity reverse(Instant postedAt, LocalDate accountingDate) {
        requireReversible();
        List<Line> reversed = lines.stream()
                .map(line -> new Line(
                        line.getLedgerAccount(),
                        line.getAccountId(),
                        line.getSide().opposite(),
                        line.getAmount()))
                .toList();
        JournalEntryEntity reversal = create(EntryType.REVERSAL, postedAt, accountingDate, reversed);
        reversal.reversalOf = id;
        status = Status.REVERSED;
        return reversal;
    }

    // 잔액을 바꾸기 전에 먼저 부른다. reverse() 는 상태를 바꾸므로 다른 검사가 모두 끝난 뒤에 부른다
    void requireReversible() {
        if (id == null) {
            throw new IllegalStateException("entry must be saved before reversal");
        }
        if (entryType == EntryType.REVERSAL) {
            throw new BusinessException(ErrorCode.TRANSACTION_NOT_CANCELABLE);
        }
        if (status == Status.REVERSED) {
            throw new BusinessException(ErrorCode.TRANSACTION_ALREADY_CANCELED);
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

    LocalDate getAccountingDate() {
        return accountingDate;
    }

    UUID getPublicId() {
        return publicId;
    }

    Status getStatus() {
        return status;
    }

    Long getReversalOf() {
        return reversalOf;
    }

    List<JournalLineEntity> getLines() {
        return List.copyOf(lines);
    }

    // 값을 추가하면 ck_journal_entries_entry_type 도 새 마이그레이션으로 바꾼다. 안 바꾸면 DB 가 저장을 거부한다
    enum EntryType {
        DEPOSIT,
        WITHDRAWAL,
        TRANSFER,
        REVERSAL
    }

    // ck_journal_entries_status 와 같은 값. 원장에서 허용하는 UPDATE 는 POSTED → REVERSED 하나다(DB 트리거)
    enum Status {
        POSTED,
        REVERSED
    }

    // 저장 전의 분개 줄 한 칸. DB 의 줄 단위 CHECK 와 같은 규칙을 만들 때 미리 본다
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
            // 소수는 DB 가 반올림해 저장해 차대가 맞아도 다른 금액이 남는다
            if (amount.stripTrailingZeros().scale() > 0) {
                throw new IllegalArgumentException("line amount must be a whole number of won");
            }
        }
    }
}
