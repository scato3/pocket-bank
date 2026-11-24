package com.pocketbank.account.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Locale;
import org.junit.jupiter.api.Test;

class AccountNumberTest {

    @Test
    void 일련번호를_지점코드와_10자리_번호로_만든다() {
        // 0으로 안 채우면 문자열 정렬에서 "100-12"가 "100-7"보다 앞에 온다
        assertThat(AccountNumber.format(7)).isEqualTo("100-0000000007");
        assertThat(AccountNumber.format(1)).isEqualTo("100-0000000001");
        assertThat(AccountNumber.format(9_999_999_999L)).isEqualTo("100-9999999999");
    }

    @Test
    void 서버_기본_언어가_달라도_숫자는_0부터_9로_만든다() {
        Locale original = Locale.getDefault();
        try {
            // String.format 은 기본 Locale 의 숫자를 써서 "100-۰۰۰۰۰۰۰۰۰۷" 이 나온다
            // UNIQUE 는 통과해 저장되지만 "100-0000000007"로 조회하면 못 찾는다
            Locale.setDefault(Locale.forLanguageTag("fa-IR"));

            assertThat(AccountNumber.format(7)).isEqualTo("100-0000000007");
        } finally {
            Locale.setDefault(original); // 안 되돌리면 같은 JVM 의 다른 테스트로 샌다
        }
    }

    @Test
    void 만든_계좌번호는_DB_컬럼_길이_안에_들어간다() {
        assertThat(AccountNumber.format(AccountNumber.MAX_SEQUENCE))
                .hasSizeLessThanOrEqualTo(AccountEntity.ACCOUNT_NUMBER_MAX_LENGTH);
    }

    @Test
    void 범위를_벗어난_일련번호는_거부한다() {
        // 그대로 쓰면 "100--000000001" 같은 번호가 생긴다
        assertThatThrownBy(() -> AccountNumber.format(0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AccountNumber.format(-1)).isInstanceOf(IllegalArgumentException.class);
        // 시퀀스 MAXVALUE 가 막지만 형식 규칙도 스스로 지킨다
        assertThatThrownBy(() -> AccountNumber.format(10_000_000_000L)).isInstanceOf(IllegalArgumentException.class);
    }
}
