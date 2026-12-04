package com.pocketbank.account;

import static com.pocketbank.DbConstraintAssertions.assertViolates;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.pocketbank.TestcontainersConfiguration;
import java.time.DayOfWeek;
import java.time.LocalDate;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.jdbc.test.autoconfigure.JdbcTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

@JdbcTest(properties = TestcontainersConfiguration.CONNECT_AS_OWNER)
@Import(TestcontainersConfiguration.class)
class BusinessCalendarTableTest {

    @Autowired
    JdbcClient jdbcClient;

    @Test
    void 휴일_16건이_들어_있다() {
        assertThat(jdbcClient
                        .sql("SELECT COUNT(*) FROM holidays")
                        .query(Long.class)
                        .single())
                .isEqualTo(16L);
        assertThat(jdbcClient
                        .sql("SELECT name FROM holidays WHERE holiday_date = DATE '2027-07-19'")
                        .query(String.class)
                        .single())
                .isEqualTo("제헌절 대체공휴일");
    }

    @Test
    void 현재_영업일은_주말도_휴일도_아니다() {
        LocalDate businessDate = currentBusinessDate();

        assertThat(businessDate.getDayOfWeek()).isNotIn(DayOfWeek.SATURDAY, DayOfWeek.SUNDAY);
        assertThat(jdbcClient
                        .sql("SELECT COUNT(*) FROM holidays WHERE holiday_date = :d")
                        .param("d", businessDate)
                        .query(Long.class)
                        .single())
                .isZero();
        assertThat(jdbcClient
                        .sql(
                                "SELECT COUNT(*) FROM generate_series(0, :d - (now() AT TIME ZONE 'Asia/Seoul')::DATE - 1) AS i"
                                        + " WHERE EXTRACT(ISODOW FROM (now() AT TIME ZONE 'Asia/Seoul')::DATE + i) < 6"
                                        + " AND (now() AT TIME ZONE 'Asia/Seoul')::DATE + i NOT IN (SELECT holiday_date FROM holidays)")
                        .param("d", businessDate)
                        .query(Long.class)
                        .single())
                .as("실행일(KST)부터 현재 영업일 전날까지 사이의 영업일")
                .isZero();
    }

    @Test
    void 현재_영업일은_한_행뿐이다() {
        assertViolates("ck_business_day_single_row", () -> jdbcClient
                .sql("INSERT INTO business_day (id, business_date) VALUES (FALSE, DATE '2027-01-04')")
                .update());
    }

    @Test
    void 회계일_없이_넣은_전표는_DB가_거부한다() {
        assertThat(jdbcClient
                        .sql("SELECT to_regprocedure('current_business_date()') IS NULL")
                        .query(Boolean.class)
                        .single())
                .as("기본값 함수가 지워졌다")
                .isTrue();
        assertViolates("accounting_date", () -> jdbcClient
                .sql("INSERT INTO journal_entries (entry_type, posted_at) VALUES ('DEPOSIT', now())")
                .update());
    }

    // 기존 전표의 회계일을 채우려고 마이그레이션 안에서 끈 트리거가 다시 켜졌는지 본다
    @Test
    void 원장_추가_전용_트리거가_켜져_있어_회계일을_바꿀_수_없다() {
        long entryId = jdbcClient
                .sql(
                        "INSERT INTO journal_entries (entry_type, posted_at, accounting_date) VALUES ('DEPOSIT', now(), CURRENT_DATE) RETURNING id")
                .query(Long.class)
                .single();

        assertThatThrownBy(() -> jdbcClient
                        .sql("UPDATE journal_entries SET accounting_date = DATE '2000-01-03' WHERE id = :id")
                        .param("id", entryId)
                        .update())
                .hasMessageContaining("journal_append_only");
    }

    @Test
    void 앱_계정은_휴일을_읽기만_하고_현재_영업일은_바꾸기만_할_수_있다() {
        assertThat(privilege("has_table_privilege('pocketbank_app', 'holidays', 'SELECT')"))
                .isTrue();
        assertThat(privilege("has_table_privilege('pocketbank_app', 'business_day', 'SELECT')"))
                .isTrue();
        assertThat(privilege("has_any_column_privilege('pocketbank_app', 'holidays', 'INSERT, UPDATE')"))
                .isFalse();
        assertThat(privilege("has_column_privilege('pocketbank_app', 'business_day', 'business_date', 'UPDATE')"))
                .isTrue();
        assertThat(privilege("has_table_privilege('pocketbank_app', 'business_day', 'UPDATE')"))
                .as("영업일 전환의 LOCK TABLE")
                .isTrue();
        assertThat(privilege("has_any_column_privilege('pocketbank_app', 'business_day', 'INSERT')"))
                .isFalse();
        assertThat(privilege("has_table_privilege('pocketbank_app', 'holidays', 'DELETE, TRUNCATE')"))
                .isFalse();
        assertThat(privilege("has_table_privilege('pocketbank_app', 'business_day', 'DELETE, TRUNCATE')"))
                .isFalse();
    }

    private LocalDate currentBusinessDate() {
        return jdbcClient
                .sql("SELECT business_date FROM business_day")
                .query(LocalDate.class)
                .single();
    }

    private boolean privilege(String expression) {
        return jdbcClient.sql("SELECT " + expression).query(Boolean.class).single();
    }
}
