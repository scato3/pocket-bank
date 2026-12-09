package com.pocketbank.account.domain;

import static org.assertj.core.api.Assertions.assertThat;

import com.pocketbank.TestcontainersConfiguration;
import com.pocketbank.shared.ErrorReporter;
import java.time.Clock;
import java.time.LocalDate;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

// 컨텍스트의 빈(프록시)을 트랜잭션 밖에서 불러 전환이 실제로 커밋되는지 본다
// 함정: auto-commit 이 꺼져 있어 @Transactional 이 빠지면 문장이 커넥션 반납 때 롤백돼 조용히 사라진다
// 전날로 되돌려 두고 전환하므로, 끝나면 실행 전과 같은 "오늘 이후 첫 영업일"이 남는다
@DataJpaTest
@Import({
    AccountDomainTestConfig.class,
    BusinessDaySwitchJob.class,
    PendingDaysCloser.class,
    ErrorReporter.class,
    AccountAlerts.class
})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class BusinessDaySwitchJobCommitTest {

    @Autowired
    BusinessDaySwitchJob businessDaySwitchJob;

    @Autowired
    BusinessCalendar businessCalendar;

    @Autowired
    Clock clock;

    @Test
    void 전환과_마감은_각각_트랜잭션으로_커밋된다() {
        JdbcClient owner = JdbcClient.create(TestcontainersConfiguration.ownerDataSource());
        LocalDate today = LocalDate.ofInstant(clock.instant(), BusinessCalendar.BANK_ZONE);
        LocalDate target = businessCalendar.firstBusinessDayOnOrAfter(today);
        // 마지막 마감을 2주 전으로 둔다. 없으면 다른 테스트가 커밋한 가장 이른 회계일부터 매일 마감한다
        // 2주면 연휴가 있어도 그 사이에 영업일이 있다
        LocalDate lastClosed = target.minusDays(14);
        try {
            owner.sql("INSERT INTO daily_closings (business_date, closed_at) VALUES (:d, now())")
                    .param("d", lastClosed)
                    .update();
            owner.sql("UPDATE business_day SET business_date = :d")
                    .param("d", target.minusDays(1))
                    .update();
            businessDaySwitchJob.switchBusinessDay();

            assertThat(owner.sql("SELECT business_date FROM business_day")
                            .query(LocalDate.class)
                            .single())
                    .isEqualTo(target);
            assertThat(owner.sql("SELECT MAX(business_date) FROM daily_closings")
                            .query(LocalDate.class)
                            .single())
                    .isAfter(lastClosed)
                    .isBefore(target);
        } finally {
            // 마감 행이 남으면 다른 테스트의 마감할 날짜가 그 다음 날부터가 된다
            owner.sql("DELETE FROM daily_ledger_balances WHERE business_date >= :d")
                    .param("d", lastClosed)
                    .update();
            owner.sql("DELETE FROM daily_account_balances WHERE business_date >= :d")
                    .param("d", lastClosed)
                    .update();
            owner.sql("DELETE FROM daily_closings WHERE business_date >= :d")
                    .param("d", lastClosed)
                    .update();
        }
    }
}
