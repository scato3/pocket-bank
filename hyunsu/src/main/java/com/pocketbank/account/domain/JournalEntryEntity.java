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
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

// 원장은 추가만 한다. 만든 뒤 바꾸는 것은 취소 표시(status) 하나뿐이고, 취소는 차대를 뒤집은 새 전표(역분개)로 남긴다
@Entity
@Table(name = "journal_entries")
class JournalEntryEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    // 밖에 내보내는 거래번호(V12). 앱이 저장하는 전표는 여기서 만든 값만 쓰인다. 저장 전에도 값이 있고 저장 뒤 다시 읽지 않아도 된다
    // DB 기본값은 V12 이전 행과 SQL 로 바로 넣는 전표용이다
    // 빠뜨리면 Hibernate 가 null 을 그대로 넣어 DB 기본값이 쓰이지 않고, 전표를 저장하는 테스트가 모두 NOT NULL 로 실패한다(확인함)
    // 무작위(v4)다. 시각이 담긴 v7 은 색인에 유리하지만 번호만으로 거래 시각이 드러난다
    @Column(name = "public_id", nullable = false, updatable = false)
    private UUID publicId;

    @Enumerated(EnumType.STRING)
    @Column(name = "entry_type", nullable = false, updatable = false, length = 20)
    private EntryType entryType;

    @Column(name = "posted_at", nullable = false, updatable = false)
    private Instant postedAt;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 20)
    private Status status;

    // 역분개 전표가 뒤집은 원전표 번호. 연관관계 없이 ID 만 둔다(줄의 accountId 와 같은 이유)
    // updatable = false 를 빼면 원전표를 취소할 때 Hibernate UPDATE 에 이 컬럼이 섞여, status 만 UPDATE 할 수 있는
    // 앱 계정(V11)으로는 권한 오류가 난다(확인: JournalEntryRepositoryTest)
    @Column(name = "reversal_of", updatable = false)
    private Long reversalOf;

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
    // 역분개는 reverse() 로만 만든다. 여기서 만들면 원전표 번호가 없어 V10 제약(ck_journal_entries_reversal_of)에 걸린다
    static JournalEntryEntity of(EntryType entryType, Instant postedAt, List<Line> lines) {
        if (entryType == EntryType.REVERSAL) {
            throw new IllegalArgumentException("reversal entries are created by reverse()");
        }
        return create(entryType, postedAt, lines);
    }

    private static JournalEntryEntity create(EntryType entryType, Instant postedAt, List<Line> lines) {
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
        entry.status = Status.POSTED;
        entry.publicId = UUID.randomUUID();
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

    // 이 전표를 취소됨으로 바꾸고 차대를 뒤집은 역분개 전표를 돌려준다. 금액·계좌는 원전표 그대로다(전액 취소만, 사용자 결정)
    // 동시 취소는 호출하는 쪽이 원전표를 잠그고 부른다. 놓쳐도 reversal_of UNIQUE(V10)가 두 번째 역분개를 막는다
    // 취소 가능 기간(당일)과 잔액 확인은 계좌·시계를 아는 서비스가 한다
    JournalEntryEntity reverse(Instant postedAt) {
        requireReversible();
        List<Line> reversed = lines.stream()
                .map(line -> new Line(
                        line.getLedgerAccount(),
                        line.getAccountId(),
                        line.getSide().opposite(),
                        line.getAmount()))
                .toList();
        JournalEntryEntity reversal = create(EntryType.REVERSAL, postedAt, reversed);
        reversal.reversalOf = id;
        status = Status.REVERSED;
        return reversal;
    }

    // 취소 서비스가 잔액을 바꾸기 전에 먼저 부른다. reverse() 는 상태를 바꾸므로 다른 검사가 모두 끝난 뒤에 부른다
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

    // 값을 추가하면 ck_journal_entries_entry_type(마지막 정의는 V10)도 새 마이그레이션으로 함께 바꾼다. 안 바꾸면 저장할 때 DB 가 거부한다
    enum EntryType {
        DEPOSIT,
        WITHDRAWAL,
        TRANSFER,
        REVERSAL
    }

    // ck_journal_entries_status(V10)와 같은 값. 원장에서 허용하는 UPDATE 는 POSTED → REVERSED 하나다(V10 트리거)
    enum Status {
        POSTED,
        REVERSED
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
