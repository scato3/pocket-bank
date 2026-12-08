package com.pocketbank.account.domain;

import java.time.LocalDate;
import java.time.ZoneId;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

// 은행 영업일(business_day)과 휴일(holidays)
// SQL 인 이유: 둘 다 엔티티가 없는 설정성 테이블이다
@Component
class BusinessCalendar {

    // 은행의 달력 시간대. 저장은 UTC 라 하루(이체 한도)·오늘(영업일 전환)은 이 시간대로 바꿔 센다
    static final ZoneId BANK_ZONE = ZoneId.of("Asia/Seoul");

    private final JdbcClient jdbcClient;

    BusinessCalendar(JdbcClient jdbcClient) {
        this.jdbcClient = jdbcClient;
    }

    // 전표의 회계일. 호출한 트랜잭션이 끝날 때까지 공유 잠금을 쥔다
    // 함정: 잠금 없이 읽으면 자정 직전에 읽은 거래가 전환 뒤에 커밋돼, 이미 넘어간 영업일 장부에 늦게 들어간다
    // 공유 잠금끼리는 막지 않아 거래끼리는 줄 서지 않고, 전환 UPDATE 만 진행 중인 거래를 기다린다
    // 계좌 잠금이 모두 끝난 뒤에 부른다. 앞에서 부르면 계좌 잠금을 기다리는 동안 쥐고 있어, 대기 중인 전환을 사이에 두고 데드락이 난다
    LocalDate lockCurrentBusinessDate() {
        return jdbcClient
                .sql("SELECT business_date FROM business_day FOR SHARE")
                .query(LocalDate.class)
                .single();
    }

    // date 를 포함해 그 뒤 첫 영업일. 주말은 요일로, 평일 휴일은 holidays 로 본다
    LocalDate firstBusinessDayOnOrAfter(LocalDate date) {
        return jdbcClient.sql("""
                        SELECT MIN(d)
                          FROM (SELECT CAST(:date AS DATE) + i AS d FROM generate_series(0, 30) AS i) AS days
                         WHERE EXTRACT(ISODOW FROM d) < 6
                           AND d NOT IN (SELECT holiday_date FROM holidays)
                        """).param("date", date).query(LocalDate.class).single();
    }

    // 현재 영업일을 target 으로 옮긴다. 앞으로만 가서 몇 번 불러도 같고, 이미 넘어간 영업일을 되돌리지 않는다
    // 함정: 행 UPDATE 만 하면 공유 잠금(FOR SHARE)이 끊이지 않을 때 끝내 잠금을 못 얻는다. 새 공유 잠금이 기다리는 UPDATE 를
    // 건너뛰어 합류하기 때문이다. 테이블 잠금은 순서대로 줄을 서 새 거래가 전환 뒤에 선다
    // 이미 넘어갔으면 잠그지 않고 끝낸다. 테이블 잠금 동안 새 거래가 줄을 서므로 바꿀 때만 잡는다
    // 함정: 이 트랜잭션에서 계좌 등 다른 행을 잠그지 않는다. 거래는 계좌 → 영업일 순서로 잠가 데드락이 난다
    @Transactional
    boolean advanceTo(LocalDate target) {
        LocalDate current = jdbcClient
                .sql("SELECT business_date FROM business_day")
                .query(LocalDate.class)
                .single();
        if (!current.isBefore(target)) {
            return false;
        }
        jdbcClient.sql("LOCK TABLE business_day IN EXCLUSIVE MODE").update();
        return jdbcClient
                        .sql("UPDATE business_day SET business_date = :target WHERE business_date < :target")
                        .param("target", target)
                        .update()
                == 1;
    }

    boolean hasHolidaysIn(int year) {
        return jdbcClient
                .sql(
                        "SELECT EXISTS (SELECT 1 FROM holidays"
                                + " WHERE holiday_date >= make_date(:year, 1, 1) AND holiday_date < make_date(:year + 1, 1, 1))")
                .param("year", year)
                .query(Boolean.class)
                .single();
    }
}
