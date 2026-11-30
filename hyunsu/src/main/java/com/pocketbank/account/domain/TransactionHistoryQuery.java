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

// 계좌 거래 내역. 고객예금 줄 하나가 거래 한 건이다(이체 전표는 두 계좌에 한 줄씩 있다)
// 커서 페이징: "이 줄 id 보다 오래된 것"을 읽는다. 오프셋으로 읽으면 쪽을 넘기는 사이 새 거래가 들어올 때 앞 쪽의
// 마지막 거래가 다음 쪽에 다시 나온다(재현 기록: docs/changes/07-transaction-history-1.md)
// 줄 id 순서 = 커밋 순서다. 같은 계좌의 줄은 계좌 행을 잠근 트랜잭션만 넣어서(AccountService) 앞 거래가 커밋된 뒤에야
// 다음 거래가 id 를 받는다. 그래서 커서보다 작은 id 가 나중에 커밋되어 빠지는 일이 없다
// 함정: DB 가 강제하지 않는 약속이다. 원장 줄을 넣는 새 경로(이자 배치, 정정 전표 등)도 계좌 행을 잠가야 하고,
// id 생성을 IDENTITY 에서 미리 블록을 받아 두는 SEQUENCE 할당으로 바꾸면 깨진다. 깨지면 거래가 조용히 빠진다
// AccountService 처럼 계정계 정문(AccountApi)이 부르려고 public 으로 둔다
@Component
public class TransactionHistoryQuery {

    private static final QJournalLineEntity line = QJournalLineEntity.journalLineEntity;
    private static final QJournalEntryEntity entry = QJournalEntryEntity.journalEntryEntity;

    private final AccountRepository accountRepository;
    private final JPAQueryFactory queryFactory;

    TransactionHistoryQuery(AccountRepository accountRepository, EntityManager entityManager) {
        this.accountRepository = accountRepository;
        this.queryFactory = new JPAQueryFactory(entityManager);
    }

    // cursor 가 null 이면 최근 거래부터. 한 줄 더 읽어 다음 쪽이 있는지 안다
    @Transactional(readOnly = true)
    public TransactionPage findPage(String accountNumber, Long cursor, int size) {
        // 0 이면 빈 쪽에서 마지막 줄을 꺼내다 실패하고, 음수면 QueryDSL 이 limit 에서 예외를 던진다. 고객 입력 검증은 채널계가 먼저 한다
        if (size < 1 || size > TransactionPage.MAX_SIZE) {
            throw new IllegalArgumentException("size must be between 1 and " + TransactionPage.MAX_SIZE);
        }
        // 읽기만 하므로 락 없이 찾는다(잔액을 바꾸는 곳만 락 조회를 쓴다)
        long accountId = accountRepository
                .findByAccountNumber(accountNumber)
                .orElseThrow(() -> new BusinessException(ErrorCode.ACCOUNT_NOT_FOUND))
                .getId();
        List<Tuple> rows = queryFactory
                .select(line.id, entry.entryType, line.side, line.amount, entry.postedAt)
                .from(line)
                .join(line.journalEntry, entry)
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
                        typeOf(row.get(entry.entryType), row.get(line.side)),
                        row.get(line.amount),
                        row.get(entry.postedAt)))
                .toList();
        return new TransactionPage(items, nextCursor);
    }

    // default 를 두지 않는다. 전표 종류가 늘면 여기서 컴파일 오류가 나서 내역 조회만 500 이 되는 일을 막는다
    private static TransactionPage.Type typeOf(JournalEntryEntity.EntryType entryType, JournalLineEntity.Side side) {
        return switch (entryType) {
            case DEPOSIT -> TransactionPage.Type.DEPOSIT;
            case WITHDRAWAL -> TransactionPage.Type.WITHDRAWAL;
            case TRANSFER ->
                side == JournalLineEntity.Side.DEBIT
                        ? TransactionPage.Type.TRANSFER_OUT
                        : TransactionPage.Type.TRANSFER_IN;
            // 임시: 취소 전표를 만드는 경로가 아직 없어 닿지 않는다. 취소 서비스보다 먼저 표시를 넣는다(ROADMAP 8a ③-b)
            case REVERSAL -> throw new IllegalStateException("reversal entries are not shown yet");
        };
    }
}
