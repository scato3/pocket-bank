package com.pocketbank.account.domain;

import static java.util.stream.Collectors.groupingBy;
import static java.util.stream.Collectors.toList;

import com.pocketbank.account.domain.JournalLineEntity.LedgerAccount;
import com.pocketbank.account.domain.JournalLineEntity.Side;
import com.pocketbank.account.domain.TransactionMessage.Direction;
import com.pocketbank.account.domain.TransactionMessage.Movement;
import com.querydsl.core.Tuple;
import com.querydsl.jpa.impl.JPAQueryFactory;
import jakarta.persistence.EntityManager;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

// 원장(커밋된 전표)에서 거래 이벤트를 만든다. 커밋 뒤 발행과 누락 대사가 같은 내용을 보내도록 한 곳에서 만든다
@Component
class TransactionMessages {

    // 함정: IN 목록은 바인드 변수라 PostgreSQL 상한(65,535개)이 있다. 밀린 구간을 다시 보낼 때 넘지 않게 나눠 읽는다
    static final int CHUNK = 500;

    private static final QJournalEntryEntity entry = QJournalEntryEntity.journalEntryEntity;
    private static final QJournalLineEntity line = QJournalLineEntity.journalLineEntity;
    private static final QAccountEntity account = QAccountEntity.accountEntity;

    private final JPAQueryFactory queryFactory;
    private final JournalEntryRepository journalEntryRepository;

    TransactionMessages(EntityManager entityManager, JournalEntryRepository journalEntryRepository) {
        this.queryFactory = new JPAQueryFactory(entityManager);
        this.journalEntryRepository = journalEntryRepository;
    }

    // 고객 계좌가 없는 전표도 움직임 없이 돌려준다. 받는 쪽이 받았다고 기록해야 누락 대사가 다시 보내지 않는다
    @Transactional(readOnly = true)
    List<TransactionMessage> find(List<UUID> transactionIds) {
        List<TransactionMessage> messages = new ArrayList<>();
        for (int from = 0; from < transactionIds.size(); from += CHUNK) {
            messages.addAll(findChunk(transactionIds.subList(from, Math.min(from + CHUNK, transactionIds.size()))));
        }
        return messages;
    }

    // posted_at 이 (from, to] 인 전표. 누락 대사가 구간마다 한 번씩 확인한다
    @Transactional(readOnly = true)
    List<UUID> postedBetween(Instant fromExclusive, Instant toInclusive) {
        return journalEntryRepository
                .findByPostedAtGreaterThanAndPostedAtLessThanEqual(fromExclusive, toInclusive)
                .stream()
                .map(JournalEntryRepository.PublicId::publicId)
                .toList();
    }

    private List<TransactionMessage> findChunk(List<UUID> transactionIds) {
        List<Tuple> rows = queryFactory
                .select(
                        entry.publicId,
                        entry.entryType,
                        entry.postedAt,
                        entry.accountingDate,
                        account.accountNumber,
                        line.side,
                        line.amount)
                .from(entry)
                .leftJoin(line)
                .on(line.journalEntry.eq(entry), line.ledgerAccount.eq(LedgerAccount.CUSTOMER_DEPOSIT))
                // 줄은 계좌를 id 로만 가리켜 ON 조건으로 잇는다
                .leftJoin(account)
                .on(account.id.eq(line.accountId))
                .where(entry.publicId.in(transactionIds))
                .orderBy(entry.id.asc(), line.id.asc())
                .fetch();
        return rows.stream()
                .collect(groupingBy(row -> row.get(entry.publicId), LinkedHashMap::new, toList()))
                .values()
                .stream()
                .map(TransactionMessages::toMessage)
                .toList();
    }

    // 함정: 고객예금은 부채라 대변(CREDIT)이 들어온 돈, 차변(DEBIT)이 나간 돈이다
    private static TransactionMessage toMessage(List<Tuple> rows) {
        Tuple first = rows.getFirst();
        List<Movement> movements = rows.stream()
                .filter(row -> row.get(account.accountNumber) != null)
                .map(row -> new Movement(
                        row.get(account.accountNumber),
                        row.get(line.side) == Side.CREDIT ? Direction.IN : Direction.OUT,
                        row.get(line.amount)))
                .toList();
        return new TransactionMessage(
                first.get(entry.publicId),
                first.get(entry.entryType).name(),
                first.get(entry.postedAt),
                first.get(entry.accountingDate),
                movements);
    }
}
