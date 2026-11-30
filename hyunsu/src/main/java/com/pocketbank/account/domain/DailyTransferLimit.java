package com.pocketbank.account.domain;

import com.pocketbank.account.domain.JournalEntryEntity.EntryType;
import com.pocketbank.account.domain.JournalEntryEntity.Status;
import com.pocketbank.account.domain.JournalLineEntity.LedgerAccount;
import com.pocketbank.account.domain.JournalLineEntity.Side;
import com.pocketbank.shared.BusinessException;
import com.pocketbank.shared.ErrorCode;
import com.querydsl.jpa.impl.JPAQueryFactory;
import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Component;

// 계좌당 하루 이체 한도. "오늘 보낸 합계"는 원장에서 센다(이체 전표의 보내는 쪽 고객예금 차변 줄)
// 하루는 한국 날짜다. 저장은 UTC 라 한국 자정을 UTC 시각으로 바꿔 범위를 잡는다(한국은 서머타임이 없다)
// UTC 날짜로 세면 한국 새벽 0~9시 이체가 어제로 빠지고, 최근 24시간으로 세면 어제 밤 이체가 들어간다(AccountServiceTest)
@Component
@EnableConfigurationProperties(TransferLimitProperties.class)
class DailyTransferLimit {

    // 은행 업무 날짜(한국). 거래 취소 기간(당일)도 이 날짜로 본다
    static final ZoneId BANK_ZONE = ZoneId.of("Asia/Seoul");
    private static final QJournalLineEntity line = QJournalLineEntity.journalLineEntity;
    private static final QJournalEntryEntity entry = QJournalEntryEntity.journalEntryEntity;

    private final BigDecimal dailyLimit;
    private final JPAQueryFactory queryFactory;

    DailyTransferLimit(TransferLimitProperties properties, EntityManager entityManager) {
        this.dailyLimit = properties.dailyLimit();
        this.queryFactory = new JPAQueryFactory(entityManager);
    }

    // 이번 금액을 더해 한도와 같아지는 것까지는 된다. postedAt 은 이 이체가 전표에 남을 시각이다(그 시각의 한국 날짜로 센다)
    void check(long senderAccountId, BigDecimal amount, Instant postedAt) {
        ZonedDateTime todayStart = LocalDate.ofInstant(postedAt, BANK_ZONE).atStartOfDay(BANK_ZONE);
        BigDecimal sentToday = queryFactory
                // OpenFeign QueryDSL 7.7 에는 sum() 이 없고 sumAggregate() 가 같은 타입(BigDecimal)으로 돌려준다(확인: javap)
                // 줄이 없으면 SUM 은 NULL 이라 COALESCE 로 0 을 받는다
                .select(line.amount.sumAggregate().coalesce(BigDecimal.ZERO))
                .from(line)
                .join(line.journalEntry, entry)
                .where(
                        line.accountId.eq(senderAccountId),
                        line.ledgerAccount.eq(LedgerAccount.CUSTOMER_DEPOSIT),
                        line.side.eq(Side.DEBIT),
                        entry.entryType.eq(EntryType.TRANSFER),
                        // 취소한 이체는 빼서 그날 한도를 돌려준다(레슨 8a 사용자 결정). 취소는 보낸 계좌를 잠그고 상태를 바꿔
                        // 이 집계(같은 계좌 락 안)와 엇갈리지 않는다
                        entry.status.eq(Status.POSTED),
                        entry.postedAt.goe(todayStart.toInstant()),
                        entry.postedAt.lt(todayStart.plusDays(1).toInstant()))
                .fetchOne();
        if (sentToday.add(amount).compareTo(dailyLimit) > 0) {
            throw new BusinessException(ErrorCode.DAILY_TRANSFER_LIMIT_EXCEEDED);
        }
    }
}
