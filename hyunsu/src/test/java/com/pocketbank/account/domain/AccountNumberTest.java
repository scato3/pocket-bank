package com.pocketbank.account.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Locale;
import org.junit.jupiter.api.Test;

// 계좌번호 형식 규칙을 검사하는 단위 테스트. DB·스프링 없이 돈다
class AccountNumberTest {

    @Test
    void 일련번호를_지점코드와_10자리_번호로_만든다() {
        // 앞을 0으로 채워 항상 10자리. 안 채우면 "100-7", "100-12" 처럼 길이가 제각각이라
        // 사람이 읽기 어렵고, 문자열로 정렬하면 "100-12"가 "100-7"보다 앞에 온다
        assertThat(AccountNumber.format(7)).isEqualTo("100-0000000007");
        assertThat(AccountNumber.format(1)).isEqualTo("100-0000000001"); // 가장 작은 번호
        assertThat(AccountNumber.format(9_999_999_999L)).isEqualTo("100-9999999999"); // 가장 큰 번호 (시퀀스 MAXVALUE)
    }

    @Test
    void 서버_기본_언어가_달라도_숫자는_0부터_9로_만든다() {
        Locale original = Locale.getDefault(); // 테스트가 끝나면 되돌리려고 기억해 둔다
        try {
            // 서버 기본 언어(Locale)가 페르시아어로 잡힌 상황을 흉내 낸다
            // String.format 은 기본 언어의 숫자 문자를 쓰기 때문에, 대비하지 않으면 "100-۰۰۰۰۰۰۰۰۰۷" 이 만들어진다
            // 그런 번호도 UNIQUE 제약은 통과해서 저장되지만, 고객이 "100-0000000007"로 조회하면 찾지 못한다
            Locale.setDefault(Locale.forLanguageTag("fa-IR"));

            assertThat(AccountNumber.format(7)).isEqualTo("100-0000000007");
        } finally {
            Locale.setDefault(original); // 안 되돌리면 같은 JVM 에서 도는 다른 테스트까지 페르시아어 숫자를 쓰게 된다
        }
    }

    @Test
    void 만든_계좌번호는_DB_컬럼_길이_안에_들어간다() {
        // "100-" 4자 + 10자리 = 14자. 컬럼 VARCHAR(20)과 엔티티 검사(20자)를 넘으면 저장할 때 실패한다
        // 가장 긴 경우(최대 일련번호)로 확인한다. 상수를 써서, 최댓값을 바꾸면 이 테스트도 같이 따라간다
        assertThat(AccountNumber.format(AccountNumber.MAX_SEQUENCE))
                .hasSizeLessThanOrEqualTo(AccountEntity.ACCOUNT_NUMBER_MAX_LENGTH);
    }

    @Test
    void 범위를_벗어난_일련번호는_거부한다() {
        // 0 이하: 시퀀스는 1부터 시작하므로 이런 값이 오면 어딘가 잘못된 것이다. 그대로 쓰면 "100--000000001" 같은 번호가 생긴다
        assertThatThrownBy(() -> AccountNumber.format(0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AccountNumber.format(-1)).isInstanceOf(IllegalArgumentException.class);
        // 11자리: 10자리 형식이 깨진다. 시퀀스 MAXVALUE 가 막지만, 형식 규칙도 스스로 지킨다
        assertThatThrownBy(() -> AccountNumber.format(10_000_000_000L)).isInstanceOf(IllegalArgumentException.class);
    }
}
