package com.pocketbank.account.domain;

import static org.assertj.core.api.Assertions.assertThat;

import com.pocketbank.TestcontainersConfiguration;
import com.pocketbank.shared.ErrorReporter;
import com.pocketbank.shared.SchedulerLockConfig;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

// 인스턴스 두 개가 같은 시각에 영업일 전환·마감을 돌리는 장면. 같은 빈을 두 스레드로 불러 흉내 낸다
// 두 작업이 마감할 날짜를 고른 뒤 마감 INSERT 앞에서 멈추도록, 소유자 세션이 마감 테이블을 잠갔다가 푼다
@DataJpaTest
@Import({
    AccountDomainTestConfig.class,
    BusinessDaySwitchJob.class,
    PendingDaysCloser.class,
    ErrorReporter.class,
    AccountAlerts.class
})
@ImportAutoConfiguration(SchedulerLockConfig.class)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class BusinessDaySwitchJobInstancesTest {

    @Autowired
    BusinessDaySwitchJob businessDaySwitchJob;

    @Autowired
    BusinessCalendar businessCalendar;

    @Autowired
    Clock clock;

    JdbcClient owner;
    LocalDate target;
    LocalDate lastClosed;

    @BeforeEach
    void 전날로_되돌리기() {
        owner = JdbcClient.create(TestcontainersConfiguration.ownerDataSource());
        // 컨텍스트가 뜰 때 앱 시작 따라잡기가 같은 잠금을 잡아 lockAtLeastFor 동안 남는다. 풀어 둔다
        // 함정: 행을 지우면 안 된다. ShedLock 은 한 번 만든 행을 기억해 UPDATE 만 시도하고, 0행이면 잠겼다고 본다
        releaseLocks();
        LocalDate today = LocalDate.ofInstant(clock.instant(), BusinessCalendar.BANK_ZONE);
        target = businessCalendar.firstBusinessDayOnOrAfter(today);
        // 마지막 마감을 2주 전으로 둔다. 연휴가 있어도 그 사이에 마감할 영업일이 있다
        lastClosed = target.minusDays(14);
        owner.sql("INSERT INTO daily_closings (business_date, closed_at) VALUES (:d, now())")
                .param("d", lastClosed)
                .update();
        owner.sql("UPDATE business_day SET business_date = :d")
                .param("d", target.minusDays(1))
                .update();
    }

    @AfterEach
    void 마감과_잠금_지우기() {
        releaseLocks();
        for (String table : List.of("daily_ledger_balances", "daily_account_balances", "daily_closings")) {
            owner.sql("DELETE FROM " + table + " WHERE business_date >= :d")
                    .param("d", lastClosed)
                    .update();
        }
    }

    @Test
    void 두_인스턴스가_같은_시각에_돌려도_마감이_겹쳐_실패하지_않는다() throws Exception {
        CompletableFuture<Void> first;
        CompletableFuture<Void> second;
        try (Connection lockHolder =
                TestcontainersConfiguration.ownerDataSource().getConnection()) {
            lockHolder.setAutoCommit(false);
            try (Statement statement = lockHolder.createStatement()) {
                // 읽기는 막지 않고 INSERT 만 막는다
                statement.execute("LOCK TABLE daily_closings IN SHARE ROW EXCLUSIVE MODE");
            }
            first = CompletableFuture.runAsync(businessDaySwitchJob::switchBusinessDay);
            second = CompletableFuture.runAsync(businessDaySwitchJob::switchBusinessDay);
            awaitBothBlockedOrOneDone(first, second);
            lockHolder.rollback();
        }

        assertThat(errorOf(first)).as("first").isNull();
        assertThat(errorOf(second)).as("second").isNull();
        assertThat(owner.sql("SELECT business_date FROM business_day")
                        .query(LocalDate.class)
                        .single())
                .isEqualTo(target);
    }

    @Test
    void 앱_시작_따라잡기_바로_뒤의_전환_실행을_건너뛰지_않는다() {
        // 자정 직전에 재시작한 장면. 시작 따라잡기의 잠금이 남아 있으면 자정 전환이 모든 인스턴스에서 건너뛴다
        businessDaySwitchJob.switchAndCatchUpOnStartup();
        owner.sql("UPDATE business_day SET business_date = :d")
                .param("d", target.minusDays(1))
                .update();

        businessDaySwitchJob.switchBusinessDay();

        assertThat(businessDate()).isEqualTo(target);
    }

    @Test
    void 다른_인스턴스가_잠금을_쥐고_있어도_앱_시작_때_영업일은_맞춘다() {
        owner.sql("UPDATE shedlock SET lock_until = timezone('utc', CURRENT_TIMESTAMP) + interval '5 minutes',"
                        + " locked_by = 'other-instance' WHERE name = 'business-day-switch'")
                .update();

        businessDaySwitchJob.switchAndCatchUpOnStartup();

        assertThat(businessDate()).isEqualTo(target);
    }

    private LocalDate businessDate() {
        return owner.sql("SELECT business_date FROM business_day")
                .query(LocalDate.class)
                .single();
    }

    // 잠금이 없으면 둘 다 마감 INSERT 에서 기다린다. 잠금이 있으면 한쪽은 바로 끝난다
    private void awaitBothBlockedOrOneDone(CompletableFuture<Void> first, CompletableFuture<Void> second)
            throws InterruptedException {
        Instant deadline = Instant.now().plus(Duration.ofSeconds(2));
        while (Instant.now().isBefore(deadline)) {
            if (first.isDone() || second.isDone() || waitersOnClosings() == 2) {
                return;
            }
            Thread.sleep(20);
        }
    }

    private void releaseLocks() {
        owner.sql("UPDATE shedlock SET lock_until = timezone('utc', CURRENT_TIMESTAMP)")
                .update();
    }

    private int waitersOnClosings() {
        return owner.sql("SELECT count(*) FROM pg_locks WHERE relation = 'daily_closings'::regclass AND NOT granted")
                .query(Integer.class)
                .single();
    }

    private static Throwable errorOf(CompletableFuture<Void> job) throws Exception {
        try {
            job.get(10, TimeUnit.SECONDS);
            return null;
        } catch (java.util.concurrent.ExecutionException e) {
            return e.getCause() instanceof CompletionException c ? c.getCause() : e.getCause();
        }
    }
}
