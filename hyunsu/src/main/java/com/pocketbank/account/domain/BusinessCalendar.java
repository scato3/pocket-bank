package com.pocketbank.account.domain;

import java.time.LocalDate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

// 은행 영업일(business_day)
// SQL 인 이유: business_day 는 엔티티가 없는 한 행짜리 테이블이다
@Component
class BusinessCalendar {

    private final JdbcClient jdbcClient;

    BusinessCalendar(JdbcClient jdbcClient) {
        this.jdbcClient = jdbcClient;
    }

    // 전표의 회계일. 호출한 트랜잭션이 끝날 때까지 공유 잠금을 쥔다
    // 함정: 잠금 없이 읽으면 자정 직전에 읽은 거래가 전환 뒤에 커밋돼, 이미 넘어간 영업일 장부에 늦게 들어간다
    // 공유 잠금끼리는 막지 않아 거래끼리는 줄 서지 않고, 전환 UPDATE 만 진행 중인 거래를 기다린다
    // 전표를 만들기 직전, 잠금·검사가 끝난 뒤에 부른다. 앞에서 부르면 계좌 잠금을 기다리는 동안에도 쥐어 전환이 더 기다린다
    LocalDate lockCurrentBusinessDate() {
        return jdbcClient
                .sql("SELECT business_date FROM business_day FOR SHARE")
                .query(LocalDate.class)
                .single();
    }
}
