package com.pocketbank.account.domain;

import com.pocketbank.account.TransactionPage;
import com.pocketbank.account.domain.JournalLineEntity.LedgerAccount;
import com.pocketbank.shared.BusinessException;
import com.pocketbank.shared.ErrorCode;
import com.querydsl.core.Tuple;
import com.querydsl.jpa.impl.JPAQueryFactory;
import jakarta.persistence.EntityManager;
import java.util.List;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

// 계좌 거래 내역 조회. 고객예금 줄 하나가 거래 한 건이다
// 커서(줄 id) 페이징이다. 오프셋은 쪽을 넘기는 사이 새 거래가 들어오면 같은 거래가 다음 쪽에 또 나온다
// 함정: "줄 id 순서 = 커밋 순서"는 원장 줄을 넣는 모든 경로가 계좌 행을 잠가야 성립한다. 블록 할당 SEQUENCE 로
// 바꿔도 깨진다. 깨지면 내역에서 거래가 조용히 빠진다
@Component
public class TransactionHistoryQuery {

    private static final QJournalLineEntity line = QJournalLineEntity.journalLineEntity;
    private static final QJournalEntryEntity entry = QJournalEntryEntity.journalEntryEntity;
    // 취소 줄의 원거래. 원전표를 id(reversalOf)로만 가리켜 ON 조건으로 잇는다
    private static final QJournalEntryEntity original = new QJournalEntryEntity("original");

    private final AccountRepository accountRepository;
    private final JPAQueryFactory queryFactory;

    TransactionHistoryQuery(AccountRepository accountRepository, EntityManager entityManager) {
        this.accountRepository = accountRepository;
        this.queryFactory = new JPAQueryFactory(entityManager);
    }

    // cursor 가 null 이면 최근 거래부터. 한 줄 더 읽어 다음 쪽이 있는지 안다
    @Transactional(readOnly = true)
    public TransactionPage findPage(String accountNumber, Long cursor, int size) {
        if (size < 1 || size > TransactionPage.MAX_SIZE) {
            throw new IllegalArgumentException("size must be between 1 and " + TransactionPage.MAX_SIZE);
        }
        // 읽기만 하므로 락 없이 찾는다
        long accountId = accountRepository
                .findByAccountNumber(accountNumber)
                .orElseThrow(() -> new BusinessException(ErrorCode.ACCOUNT_NOT_FOUND))
                .getId();
        List<Tuple> rows = queryFactory
                .select(
                        line.id,
                        entry.publicId,
                        entry.entryType,
                        original.entryType,
                        line.side,
                        line.amount,
                        entry.postedAt)
                .from(line)
                .join(line.journalEntry, entry)
                // 취소 줄만 원거래가 있다. 내부 조인이면 원거래·입출금 줄이 모두 빠진다
                .leftJoin(original)
                .on(original.id.eq(entry.reversalOf))
                // where 의 null 조건은 빠진다. 첫 쪽은 커서 조건 없이 나간다
                .where(
                        line.accountId.eq(accountId),
                        line.ledgerAccount.eq(LedgerAccount.CUSTOMER_DEPOSIT),
                        cursor == null ? null : line.id.lt(cursor))
                .orderBy(line.id.desc())
                .limit(size + 1)
                .fetch();
        boolean hasNext = rows.size() > size;
        List<Tuple> page = hasNext ? rows.subList(0, size) : rows;
        Long nextCursor = hasNext ? page.getLast().get(line.id) : null;
        List<TransactionPage.Item> items = page.stream()
                .map(row -> new TransactionPage.Item(
                        row.get(entry.publicId),
                        typeOf(row.get(entry.entryType), row.get(original.entryType), row.get(line.side)),
                        row.get(line.amount),
                        row.get(entry.postedAt)))
                .toList();
        return new TransactionPage(items, nextCursor);
    }

    // default 를 두지 않는다. 전표 종류가 늘면 컴파일 오류로 드러난다
    private static TransactionPage.Type typeOf(
            JournalEntryEntity.EntryType entryType,
            JournalEntryEntity.EntryType originalType,
            JournalLineEntity.Side side) {
        return switch (entryType) {
            case DEPOSIT -> TransactionPage.Type.DEPOSIT;
            case WITHDRAWAL -> TransactionPage.Type.WITHDRAWAL;
            case TRANSFER ->
                side == JournalLineEntity.Side.DEBIT
                        ? TransactionPage.Type.TRANSFER_OUT
                        : TransactionPage.Type.TRANSFER_IN;
            case REVERSAL -> canceledTypeOf(originalType, side);
        };
    }

    // 취소 줄은 원거래와 차대가 반대다. 보낸 계좌는 원래 차변이라 이체 취소 줄은 대변이다
    private static TransactionPage.Type canceledTypeOf(
            JournalEntryEntity.EntryType originalType, JournalLineEntity.Side side) {
        return switch (originalType) {
            case DEPOSIT -> TransactionPage.Type.DEPOSIT_CANCELED;
            case WITHDRAWAL -> TransactionPage.Type.WITHDRAWAL_CANCELED;
            case TRANSFER ->
                side == JournalLineEntity.Side.CREDIT
                        ? TransactionPage.Type.TRANSFER_OUT_CANCELED
                        : TransactionPage.Type.TRANSFER_IN_CANCELED;
            case REVERSAL -> throw new IllegalStateException("reversal must not point to a reversal");
            // 원거래가 없으면 DB 제약(fk_journal_entries_reversal_of)을 어긴 데이터다
            case null -> throw new IllegalStateException("reversal must point to its original entry");
        };
    }
}
