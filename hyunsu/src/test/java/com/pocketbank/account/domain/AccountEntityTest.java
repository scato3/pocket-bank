package com.pocketbank.account.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.pocketbank.account.AccountStatus;
import java.time.Instant;
import org.junit.jupiter.api.Test;

// 엔티티의 개설 규칙만 검사하는 단위 테스트. DB·스프링 없이 돌아서 빠르다
// (엔티티와 테이블이 맞는지는 앱 전체를 띄우는 HealthControllerTest 가 스키마 검증으로 확인한다)
class AccountEntityTest {

    private static final Instant NOW = Instant.parse("2026-11-17T00:00:00Z"); // 테스트용 고정 시각

    @Test
    void 개설하면_잔액은_0_상태는_ACTIVE다() {
        AccountEntity account = AccountEntity.open("100-0000000001", "홍길동", NOW);

        // 잔액 초기값이 빠지면 null 이 되어 이후 입출금 계산에서 NPE 가 난다
        assertThat(account.getBalance()).isEqualByComparingTo("0"); // BigDecimal 은 equals 대신 compareTo 로 비교
        // 상태 초기값이 빠지면 null 이 되어 DB NOT NULL 제약에서 저장이 실패한다
        assertThat(account.getStatus()).isEqualTo(AccountStatus.ACTIVE);
        assertThat(account.getAccountNumber()).isEqualTo("100-0000000001"); // 넘긴 계좌번호 그대로
        assertThat(account.getOpenedAt()).isEqualTo(NOW); // 넘긴 시각 그대로 (엔티티가 몰래 현재 시각을 쓰지 않는다)
    }

    @Test
    void 개설_시각은_마이크로초까지만_남긴다() {
        // DB(TIMESTAMPTZ)가 마이크로초까지만 저장하므로, 객체도 처음부터 같은 정밀도로 맞춰 둔다
        AccountEntity account =
                AccountEntity.open("100-0000000001", "홍길동", Instant.parse("2026-11-17T01:02:03.123456789Z"));

        // 잘라 내기(…456)여야 한다. 반올림(…457)이면 끝자리가 올라가 59.9999995초 같은 값이 다음 날로 넘어갈 수 있다
        assertThat(account.getOpenedAt()).isEqualTo(Instant.parse("2026-11-17T01:02:03.123456Z"));
    }

    @Test
    void 예금주_이름의_앞뒤_공백은_제거된다() {
        AccountEntity account = AccountEntity.open("100-0000000001", "  홍길동 ", NOW);

        // 공백을 안 지우면 "홍길동"과 " 홍길동"이 다른 이름으로 저장되어 검색·비교가 어긋난다
        assertThat(account.getOwnerName()).isEqualTo("홍길동");
    }

    @Test
    void 예금주_이름이_비어_있으면_개설할_수_없다() {
        // 빈 문자열·공백만·null 모두 거부. 공백만 있는 이름은 DB NOT NULL 제약으로도 못 막는다
        assertThatThrownBy(() -> AccountEntity.open("100-0000000001", "", NOW))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AccountEntity.open("100-0000000001", "   ", NOW))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AccountEntity.open("100-0000000001", null, NOW))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void 예금주_이름이_50자를_넘으면_개설할_수_없다() {
        // 엔티티에서 안 막으면 INSERT 할 때 DB 가 길이 초과 오류를 낸다 (원인을 알기 어려운 500 오류)
        assertThatThrownBy(() -> AccountEntity.open("100-0000000001", "가".repeat(51), NOW))
                .isInstanceOf(IllegalArgumentException.class);
        // 경계값: 정확히 50자는 허용
        assertThat(AccountEntity.open("100-0000000001", "가".repeat(50), NOW).getOwnerName())
                .hasSize(50);
        // 길이는 공백을 지운 뒤에 잰다: 앞뒤 공백 포함 52자지만 지우면 50자라 허용돼야 한다
        assertThat(AccountEntity.open("100-0000000001", " " + "가".repeat(50) + " ", NOW)
                        .getOwnerName())
                .hasSize(50);
    }

    @Test
    void 계좌번호가_비었거나_20자를_넘으면_개설할_수_없다() {
        // 빈 계좌번호는 NOT NULL 로 못 막아 그대로 저장된다. 20자 초과는 INSERT 때 DB 오류가 난다
        assertThatThrownBy(() -> AccountEntity.open(" ", "홍길동", NOW)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AccountEntity.open(null, "홍길동", NOW)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AccountEntity.open("1".repeat(21), "홍길동", NOW))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void 개설_시각이_없으면_개설할_수_없다() {
        // 시각 없이 저장하면 DB NOT NULL 제약에서 실패한다. 엔티티를 만드는 순간 막아야 원인이 분명하다
        assertThatThrownBy(() -> AccountEntity.open("100-0000000001", "홍길동", null))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
