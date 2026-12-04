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
// 과거 날짜로 되돌려 두고 전환하므로, 끝나면 실행 전과 같은 "오늘 이후 첫 영업일"이 남는다
@DataJpaTest
@Import({AccountDomainTestConfig.class, BusinessDaySwitchJob.class, ErrorReporter.class})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class BusinessDaySwitchJobCommitTest {

    @Autowired
    BusinessDaySwitchJob businessDaySwitchJob;

    @Autowired
    BusinessCalendar businessCalendar;

    @Autowired
    Clock clock;

    @Test
    void 전환은_트랜잭션으로_커밋된다() {
        JdbcClient owner = JdbcClient.create(TestcontainersConfiguration.ownerDataSource());
        owner.sql("UPDATE business_day SET business_date = DATE '2000-01-03'").update();

        businessDaySwitchJob.switchBusinessDay();

        LocalDate today = LocalDate.ofInstant(clock.instant(), DailyTransferLimit.BANK_ZONE);
        assertThat(owner.sql("SELECT business_date FROM business_day")
                        .query(LocalDate.class)
                        .single())
                .isEqualTo(businessCalendar.firstBusinessDayOnOrAfter(today));
    }
}
