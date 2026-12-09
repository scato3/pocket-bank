package com.pocketbank.shared;

import javax.sql.DataSource;
import net.javacrumbs.shedlock.core.LockProvider;
import net.javacrumbs.shedlock.provider.jdbctemplate.JdbcTemplateLockProvider;
import net.javacrumbs.shedlock.spring.annotation.EnableSchedulerLock;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;

// 예약 작업(@SchedulerLock)을 인스턴스 하나에서만 돌린다. 잠금은 그 서비스 DB 의 shedlock 테이블에서 작업 이름마다 한 행이다
// DB 가 있는 서비스에서만 켜진다(채널계는 예약 작업도 DB 도 없다)
// 함정: 작업이 lockAtMostFor 보다 오래 돌면 잠금이 풀려 다른 인스턴스가 함께 돈다. 작업마다 가장 긴 실행 시간보다 넉넉히 둔다
// 함정: 짧은 작업은 금방 잠금을 푼다. 시계가 조금 늦은 인스턴스가 같은 시각 실행을 뒤늦게 시작하면 또 돈다. lockAtLeastFor 만큼은 잡아 둔다
@AutoConfiguration(afterName = "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration")
@ConditionalOnBean(DataSource.class)
@EnableSchedulerLock(defaultLockAtMostFor = "PT10M", defaultLockAtLeastFor = "PT30S")
public class SchedulerLockConfig {

    // 잠금 시각은 DB 시계로 정한다. 인스턴스마다 시계가 어긋나도 잠금이 언제 풀리는지가 한 기준이다
    @Bean
    LockProvider lockProvider(DataSource dataSource) {
        return new JdbcTemplateLockProvider(JdbcTemplateLockProvider.Configuration.builder()
                .withJdbcTemplate(new JdbcTemplate(dataSource))
                .usingDbTime()
                .build());
    }
}
