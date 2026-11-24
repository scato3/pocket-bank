package com.pocketbank.account.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.pocketbank.account.AccountStatus;
import java.time.Instant;
import org.junit.jupiter.api.Test;

// 엔티티와 테이블이 맞는지는 여기서 보지 않는다. JPA 를 띄우는 테스트가 ddl-auto: validate 로 확인한다
class AccountEntityTest {

    private static final Instant NOW = Instant.parse("2026-11-17T00:00:00Z");

    @Test
    void 개설하면_잔액은_0_상태는_ACTIVE다() {
        AccountEntity account = AccountEntity.open("100-0000000001", "홍길동", NOW);

        assertThat(account.getBalance()).isEqualByComparingTo("0");
        assertThat(account.getStatus()).isEqualTo(AccountStatus.ACTIVE);
        assertThat(account.getAccountNumber()).isEqualTo("100-0000000001");
        assertThat(account.getOpenedAt()).isEqualTo(NOW); // 엔티티가 몰래 현재 시각을 쓰지 않는다
    }

    @Test
    void 개설_시각은_마이크로초까지만_남긴다() {
        // TIMESTAMPTZ 가 마이크로초까지만 저장해서, 객체도 처음부터 같은 정밀도로 맞춘다
        AccountEntity account =
                AccountEntity.open("100-0000000001", "홍길동", Instant.parse("2026-11-17T01:02:03.123456789Z"));

        // 반올림(…457)이 아니라 잘라 내기(…456). 반올림하면 59.9999995초가 다음 날로 넘어갈 수 있다
        assertThat(account.getOpenedAt()).isEqualTo(Instant.parse("2026-11-17T01:02:03.123456Z"));
    }

    @Test
    void 예금주_이름의_앞뒤_공백은_제거된다() {
        AccountEntity account = AccountEntity.open("100-0000000001", "  홍길동 ", NOW);

        assertThat(account.getOwnerName()).isEqualTo("홍길동");
    }

    @Test
    void 전각_공백도_앞뒤에서_제거된다() {
        // 한글 입력기에서 들어가는 전각 공백(U+3000). trim() 은 U+0020 이하만 지워서 strip() 을 trim() 으로 바꾸면 실패한다
        AccountEntity account = AccountEntity.open("100-0000000001", "\u3000홍길동\u3000", NOW);

        assertThat(account.getOwnerName()).isEqualTo("홍길동");
    }

    @Test
    void 이름_길이는_DB와_같은_기준인_글자_수로_잰다() {
        // BMP 밖 문자는 String.length() 로는 2, PostgreSQL VARCHAR 로는 1글자다
        String extendedHan = "\uD840\uDC00"; // "𠀀"(U+20000)
        // length() 로 재면 50글자를 100으로 세어 잘못 거부한다
        assertThat(AccountEntity.open("100-0000000001", extendedHan.repeat(50), NOW)
                        .getOwnerName())
                .hasSize(100);
        assertThatThrownBy(() -> AccountEntity.open("100-0000000001", extendedHan.repeat(51), NOW))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void 예금주_이름이_비어_있으면_개설할_수_없다() {
        // 공백만 있는 이름은 DB NOT NULL 로도 못 막는다
        assertThatThrownBy(() -> AccountEntity.open("100-0000000001", "", NOW))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AccountEntity.open("100-0000000001", "   ", NOW))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AccountEntity.open("100-0000000001", null, NOW))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void 예금주_이름이_50자를_넘으면_개설할_수_없다() {
        // 엔티티에서 안 막으면 INSERT 때 DB 길이 초과로 원인을 알기 어려운 500 이 된다
        assertThatThrownBy(() -> AccountEntity.open("100-0000000001", "가".repeat(51), NOW))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(AccountEntity.open("100-0000000001", "가".repeat(50), NOW).getOwnerName())
                .hasSize(50);
        // 길이는 공백을 지운 뒤에 잰다
        assertThat(AccountEntity.open("100-0000000001", " " + "가".repeat(50) + " ", NOW)
                        .getOwnerName())
                .hasSize(50);
    }

    @Test
    void 계좌번호가_비었거나_20자를_넘으면_개설할_수_없다() {
        // 공백 계좌번호는 NOT NULL 로 못 막는다
        assertThatThrownBy(() -> AccountEntity.open(" ", "홍길동", NOW)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AccountEntity.open(null, "홍길동", NOW)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AccountEntity.open("1".repeat(21), "홍길동", NOW))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void 개설_시각이_없으면_개설할_수_없다() {
        assertThatThrownBy(() -> AccountEntity.open("100-0000000001", "홍길동", null))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
