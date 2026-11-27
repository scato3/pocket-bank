package com.pocketbank.account.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import com.pocketbank.account.AccountStatus;
import com.pocketbank.shared.BusinessException;
import com.pocketbank.shared.ErrorCode;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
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
        // 한글 입력기에서 들어가는 전각 공백(U+3000). 공백 제거를 trim() 으로 바꾸면 실패한다(trim() 은 U+0020 이하만 지운다)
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
        assertRejectedName(() -> AccountEntity.open("100-0000000001", extendedHan.repeat(51), NOW));
    }

    @Test
    void 예금주_이름이_비어_있으면_개설할_수_없다() {
        // 공백만 있는 이름은 DB NOT NULL 로도 못 막는다
        assertRejectedName(() -> AccountEntity.open("100-0000000001", "", NOW));
        assertRejectedName(() -> AccountEntity.open("100-0000000001", "   ", NOW));
        assertRejectedName(() -> AccountEntity.open("100-0000000001", null, NOW));
    }

    @Test
    void 이름에_제어_문자나_보이지_않는_문자가_있으면_개설할_수_없다() {
        // NUL 은 검증을 다 통과한 뒤 PostgreSQL 이 저장을 거부해 500 이 났다(⑤-a 검증에서 확인)
        assertRejectedName(() -> AccountEntity.open("100-0000000001", "홍\u0000길동", NOW));
        assertRejectedName(() -> AccountEntity.open("100-0000000001", "홍\u0007", NOW));
        // 폭 없는 공백(서식 문자)과 짝 없는 서로게이트는 화면에 안 보이거나 깨진 글자로 저장된다
        assertRejectedName(() -> AccountEntity.open("100-0000000001", "홍\u200B길동", NOW));
        assertRejectedName(() -> AccountEntity.open("100-0000000001", "홍\uD800", NOW));
        // 가운데 줄바꿈·줄 구분자는 화면에서 줄이 바뀌어 보인다
        assertRejectedName(() -> AccountEntity.open("100-0000000001", "홍\n길동", NOW));
        assertRejectedName(() -> AccountEntity.open("100-0000000001", "홍\u2028길동", NOW));
        // 서식 문자 전체 거부는 의도한 결정이다: ZWJ 로 이은 이모지 시퀀스도 거부된다
        assertRejectedName(() -> AccountEntity.open("100-0000000001", "\uD83D\uDC68\u200D\uD83D\uDC69", NOW));
    }

    @Test
    void 앞뒤_줄바꿈과_탭은_지우고_저장한다() {
        // 복사·붙여넣기로 끝에 줄바꿈이 붙는 경우가 흔하다. 앞뒤는 받아 주고 가운데만 거부한다
        assertThat(AccountEntity.open("100-0000000001", "\t홍길동\r\n", NOW).getOwnerName())
                .isEqualTo("홍길동");
    }

    @Test
    void 유니코드_공백만_있는_이름은_빈_이름으로_본다() {
        // NBSP(U+00A0)는 Character.isWhitespace 가 false 라 isBlank·strip 이 공백으로 보지 않는다
        assertRejectedName(() -> AccountEntity.open("100-0000000001", "\u00A0\u00A0", NOW));
        assertThat(AccountEntity.open("100-0000000001", "\u00A0홍길동\u00A0", NOW).getOwnerName())
                .isEqualTo("홍길동");
    }

    @Test
    void 예금주_이름이_50자를_넘으면_개설할_수_없다() {
        // 엔티티에서 안 막으면 INSERT 때 DB 길이 초과로 원인을 알기 어려운 500 이 된다
        assertRejectedName(() -> AccountEntity.open("100-0000000001", "가".repeat(51), NOW));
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

    @Test
    void 입금하면_잔액이_늘어난다() {
        AccountEntity account = AccountEntity.open("100-0000000001", "홍길동", NOW);

        account.deposit(new BigDecimal("1000"));
        account.deposit(new BigDecimal("500"));

        assertThat(account.getBalance()).isEqualByComparingTo("1500");
    }

    @Test
    void 소수부가_0인_금액은_정수로_받는다() {
        // JSON 의 100.0, 1E+3 도 원 단위 정수다. 저장 전 값과 다시 읽은 값의 scale 이 달라지지 않게 정수로 맞춘다
        AccountEntity account = AccountEntity.open("100-0000000001", "홍길동", NOW);

        account.deposit(new BigDecimal("100.0"));
        account.deposit(new BigDecimal("1E+3"));

        assertThat(account.getBalance()).isEqualTo(new BigDecimal("1100")); // scale 까지 같은지 equals 로 본다
    }

    @Test
    void 소수_금액은_거부하고_잔액은_그대로다() {
        AccountEntity account = AccountEntity.open("100-0000000001", "홍길동", NOW);

        assertRejected(() -> account.deposit(new BigDecimal("100.5")), ErrorCode.INVALID_AMOUNT);
        assertThat(account.getBalance()).isEqualByComparingTo("0");
    }

    @Test
    void 영원_이하나_없는_금액은_거부한다() {
        AccountEntity account = AccountEntity.open("100-0000000001", "홍길동", NOW);

        for (String amount : new String[] {"0", "-1000"}) {
            assertRejected(() -> account.deposit(new BigDecimal(amount)), ErrorCode.INVALID_AMOUNT);
        }
        assertRejected(() -> account.deposit(null), ErrorCode.INVALID_AMOUNT);
        assertThat(account.getBalance()).isEqualByComparingTo("0");
    }

    @Test
    void 입금_후_잔액이_NUMERIC_19_0_최댓값을_넘으면_거부한다() {
        // 넘는 값을 그대로 두면 저장할 때 DB 가 numeric field overflow 로 거부해 500 이 된다
        AccountEntity account = AccountEntity.open("100-0000000001", "홍길동", NOW);
        account.deposit(new BigDecimal("9999999999999999999"));

        assertRejected(() -> account.deposit(BigDecimal.ONE), ErrorCode.BALANCE_LIMIT_EXCEEDED);
        assertThat(account.getBalance()).isEqualByComparingTo("9999999999999999999");
    }

    @Test
    void 지수가_큰_금액은_계산하지_않고_바로_거부한다() {
        AccountEntity account = AccountEntity.open("100-0000000001", "홍길동", NOW);

        for (String amount : new String[] {"1E+1000000000", "1E+2147483647"}) {
            assertTimeoutPreemptively(
                    Duration.ofSeconds(1),
                    () -> assertRejected(() -> account.deposit(new BigDecimal(amount)), ErrorCode.INVALID_AMOUNT));
        }
        assertThat(account.getBalance()).isEqualByComparingTo("0");
    }

    @Test
    void 출금하면_잔액이_줄고_정수로_맞춘_금액을_돌려준다() {
        AccountEntity account = AccountEntity.open("100-0000000001", "홍길동", NOW);
        account.deposit(new BigDecimal("1000"));

        BigDecimal won = account.withdraw(new BigDecimal("3E+2"));

        assertThat(won).isEqualTo(new BigDecimal("300")); // 원장에 적을 값이라 scale 까지 본다
        assertThat(account.getBalance()).isEqualByComparingTo("700");
    }

    @Test
    void 잔액과_같은_금액은_출금할_수_있다() {
        AccountEntity account = AccountEntity.open("100-0000000001", "홍길동", NOW);
        account.deposit(new BigDecimal("1000"));

        account.withdraw(new BigDecimal("1000"));

        assertThat(account.getBalance()).isEqualByComparingTo("0");
    }

    @Test
    void 잔액보다_큰_출금은_INSUFFICIENT_BALANCE이고_잔액은_그대로다() {
        AccountEntity account = AccountEntity.open("100-0000000001", "홍길동", NOW);
        account.deposit(new BigDecimal("1000"));

        assertRejected(() -> account.withdraw(new BigDecimal("1001")), ErrorCode.INSUFFICIENT_BALANCE);
        assertThat(account.getBalance()).isEqualByComparingTo("1000");
    }

    @Test
    void 출금_금액은_입금과_같은_규칙으로_거부하고_잔액_부족보다_먼저_본다() {
        // 잔액 0 인 계좌라 금액 검사가 뒤에 있으면 INSUFFICIENT_BALANCE 가 나온다
        AccountEntity account = AccountEntity.open("100-0000000001", "홍길동", NOW);

        for (String amount : new String[] {"0", "-1000", "100.5", "1E+2147483647"}) {
            assertRejected(() -> account.withdraw(new BigDecimal(amount)), ErrorCode.INVALID_AMOUNT);
        }
        assertRejected(() -> account.withdraw(null), ErrorCode.INVALID_AMOUNT);
        assertThat(account.getBalance()).isEqualByComparingTo("0");
    }

    @Test
    void 정상_계좌는_정지하고_정지를_풀_수_있다() {
        AccountEntity account = AccountEntity.open("100-0000000001", "홍길동", NOW);

        account.suspend();
        assertThat(account.getStatus()).isEqualTo(AccountStatus.SUSPENDED);

        account.reactivate();
        assertThat(account.getStatus()).isEqualTo(AccountStatus.ACTIVE);
    }

    @Test
    void 잔액이_0원인_정상_계좌는_해지할_수_있다() {
        AccountEntity account = AccountEntity.open("100-0000000001", "홍길동", NOW);

        account.close();

        assertThat(account.getStatus()).isEqualTo(AccountStatus.CLOSED);
    }

    @Test
    void 잔액이_남은_계좌는_해지할_수_없고_상태는_그대로다() {
        AccountEntity account = AccountEntity.open("100-0000000001", "홍길동", NOW);
        account.deposit(new BigDecimal("1"));

        assertRejected(account::close, ErrorCode.ACCOUNT_BALANCE_REMAINING);
        assertThat(account.getStatus()).isEqualTo(AccountStatus.ACTIVE);
    }

    @Test
    void 허용하지_않은_상태_전이는_거부하고_상태는_그대로다() {
        // 허용: ACTIVE→SUSPENDED, SUSPENDED→ACTIVE, ACTIVE→CLOSED. 나머지는 모두 거부(같은 상태로 바꾸기 포함)
        AccountEntity active = AccountEntity.open("100-0000000001", "홍길동", NOW);
        assertRejected(active::reactivate, ErrorCode.INVALID_STATUS_TRANSITION);
        assertThat(active.getStatus()).isEqualTo(AccountStatus.ACTIVE);

        AccountEntity suspended = AccountEntity.open("100-0000000002", "홍길동", NOW);
        suspended.suspend();
        assertRejected(suspended::suspend, ErrorCode.INVALID_STATUS_TRANSITION);
        assertRejected(suspended::close, ErrorCode.INVALID_STATUS_TRANSITION);
        assertThat(suspended.getStatus()).isEqualTo(AccountStatus.SUSPENDED);

        AccountEntity closed = AccountEntity.open("100-0000000003", "홍길동", NOW);
        closed.close();
        assertRejected(closed::suspend, ErrorCode.INVALID_STATUS_TRANSITION);
        assertRejected(closed::reactivate, ErrorCode.INVALID_STATUS_TRANSITION);
        assertRejected(closed::close, ErrorCode.INVALID_STATUS_TRANSITION);
        assertThat(closed.getStatus()).isEqualTo(AccountStatus.CLOSED);
    }

    @Test
    void 정지_계좌에_잔액이_있어도_해지_거부_이유는_상태다() {
        // 잔액을 비워도 해지할 수 없으니 "잔액이 남았다"고 안내하면 고객이 헛걸음한다
        AccountEntity account = AccountEntity.open("100-0000000001", "홍길동", NOW);
        account.deposit(new BigDecimal("1"));
        account.suspend();

        assertRejected(account::close, ErrorCode.INVALID_STATUS_TRANSITION);
        assertThat(account.getStatus()).isEqualTo(AccountStatus.SUSPENDED);
        assertThat(account.getBalance()).isEqualByComparingTo("1");
    }

    @Test
    void 정지_계좌는_입금은_되고_출금은_거부한다() {
        // 사용자 결정: 정지 계좌는 나가는 돈만 막는다(입금·이체 받기는 허용)
        AccountEntity account = AccountEntity.open("100-0000000001", "홍길동", NOW);
        account.deposit(new BigDecimal("1000"));
        account.suspend();

        account.deposit(new BigDecimal("500"));
        assertRejected(() -> account.withdraw(new BigDecimal("100")), ErrorCode.ACCOUNT_SUSPENDED);
        assertThat(account.getBalance()).isEqualByComparingTo("1500");
    }

    @Test
    void 해지_계좌는_입금도_출금도_거부한다() {
        AccountEntity account = AccountEntity.open("100-0000000001", "홍길동", NOW);
        account.close();

        assertRejected(() -> account.deposit(new BigDecimal("1000")), ErrorCode.ACCOUNT_CLOSED);
        assertRejected(() -> account.withdraw(new BigDecimal("1000")), ErrorCode.ACCOUNT_CLOSED);
        assertThat(account.getBalance()).isEqualByComparingTo("0");
    }

    @Test
    void 거래할_수_없는_계좌면_금액보다_상태를_먼저_알린다() {
        // 금액을 고쳐 다시 보내도 어차피 거부된다
        AccountEntity closed = AccountEntity.open("100-0000000001", "홍길동", NOW);
        closed.close();
        AccountEntity suspended = AccountEntity.open("100-0000000002", "홍길동", NOW);
        suspended.suspend();

        assertRejected(() -> closed.deposit(new BigDecimal("100.5")), ErrorCode.ACCOUNT_CLOSED);
        assertRejected(() -> closed.withdraw(null), ErrorCode.ACCOUNT_CLOSED);
        assertRejected(() -> suspended.withdraw(new BigDecimal("-1")), ErrorCode.ACCOUNT_SUSPENDED);
    }

    private static void assertRejectedName(ThrowingCallable open) {
        assertRejected(open, ErrorCode.INVALID_OWNER_NAME);
    }

    private static void assertRejected(ThrowingCallable call, ErrorCode expected) {
        assertThatThrownBy(call).isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.errorCode())
                .isEqualTo(expected));
    }
}
