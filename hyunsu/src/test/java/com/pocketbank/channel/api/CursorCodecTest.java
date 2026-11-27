package com.pocketbank.channel.api;

import static com.pocketbank.shared.BusinessErrorAssertions.assertRejected;
import static org.assertj.core.api.Assertions.assertThat;

import com.pocketbank.shared.ErrorCode;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.annotation.UserConfigurations;
import org.springframework.boot.context.properties.bind.BindException;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

class CursorCodecTest {

    // 테스트 전용 키(32바이트). 운영 키는 환경변수로만 받는다
    private static final String KEY = Base64.getEncoder().encodeToString(new byte[32]);
    private static final String ACCOUNT = "100-0000000001";

    private final CursorCodec codec = new CursorCodec(new CursorProperties(KEY));
    private final ApplicationContextRunner runner =
            new ApplicationContextRunner().withConfiguration(UserConfigurations.of(CursorCodec.class));

    @Test
    void 줄_id를_암호화했다가_같은_계좌로_되돌린다() {
        String cursor = codec.encode(ACCOUNT, 123_456_789L);

        assertThat(codec.decode(ACCOUNT, cursor)).isEqualTo(123_456_789L);
        assertThat(cursor).doesNotContain("123456789").matches("[A-Za-z0-9_-]+"); // Base64URL, 패딩 없음
    }

    @Test
    void 같은_값도_매번_다른_커서가_된다() {
        // nonce 를 매번 새로 만든다. 같으면 커서끼리 비교해 같은 위치인지 알 수 있다
        assertThat(codec.encode(ACCOUNT, 1L)).isNotEqualTo(codec.encode(ACCOUNT, 1L));
    }

    @Test
    void 다른_계좌에서_발급한_커서는_쓸_수_없다() {
        String cursor = codec.encode(ACCOUNT, 1L);

        assertInvalid(() -> codec.decode("100-0000000002", cursor));
    }

    @Test
    void 한_바이트라도_바꾼_커서는_거부한다() {
        // 글자가 아니라 바이트를 바꾼다. Base64 마지막 글자의 아래 비트는 버려져 글자를 바꿔도 같은 바이트일 수 있다
        byte[] raw = Base64.getUrlDecoder().decode(codec.encode(ACCOUNT, 1L));
        for (int i = 0; i < raw.length; i++) {
            byte[] tampered = raw.clone();
            tampered[i] ^= 0x01;
            assertInvalid(() -> codec.decode(ACCOUNT, urlBase64(tampered)));
        }
    }

    @Test
    void 같은_바이트를_다르게_쓴_커서도_거부한다() {
        // 50글자 커서의 마지막 글자는 아래 4비트가 버려진다. 그 비트만 바꾼 글자는 같은 바이트로 풀린다
        String cursor = codec.encode(ACCOUNT, 1L);
        char last = cursor.charAt(cursor.length() - 1);
        String alias = cursor.substring(0, cursor.length() - 1) + (char) (last + 1);
        assertThat(Base64.getUrlDecoder().decode(alias))
                .isEqualTo(Base64.getUrlDecoder().decode(cursor));

        assertInvalid(() -> codec.decode(ACCOUNT, alias));
    }

    @Test
    void 커서가_null이면_거부한다() {
        assertInvalid(() -> codec.decode(ACCOUNT, null));
    }

    @ParameterizedTest
    // AAAAAAAAAAAAAA: 0 바이트 10개를 Base64URL 로 쓴 값(형식은 맞고 길이가 짧다)
    @ValueSource(strings = {"", "!!!", "abc", "AAAAAAAAAAAAAA", "123456789"})
    void 형식이_틀린_커서는_거부한다(String cursor) {
        assertInvalid(() -> codec.decode(ACCOUNT, cursor));
    }

    @Test
    void 다른_키로_만든_커서는_거부한다() {
        byte[] otherKey = new byte[32];
        otherKey[0] = 1;
        CursorCodec other =
                new CursorCodec(new CursorProperties(Base64.getEncoder().encodeToString(otherKey)));

        assertInvalid(() -> codec.decode(ACCOUNT, other.encode(ACCOUNT, 1L)));
    }

    @Test
    void 모르는_버전의_커서는_거부한다() {
        byte[] raw = Base64.getUrlDecoder().decode(codec.encode(ACCOUNT, 1L));
        raw[0] = 99;

        assertInvalid(() -> codec.decode(ACCOUNT, urlBase64(raw)));
    }

    @ParameterizedTest
    // c2l4…: "sixteen-byte-key"(16바이트)의 Base64. 잘린 실제 키처럼 그럴듯한 값이라 시작 실패 보고(로그)에 나오면 안 된다
    @ValueSource(strings = {"", "not-base64!!", "c2l4dGVlbi1ieXRlLWtleQ=="})
    void 키가_없거나_Base64가_아니거나_32바이트가_아니면_앱이_시작하지_않는다(String key) {
        runner.withPropertyValues("pocketbank.cursor.key=" + key).run(context -> {
            assertThat(context).hasFailed();
            List<Throwable> chain = causes(context.getStartupFailure());
            // 우리 검증이 실패시킨 것이다(다른 이유로 실패해도 통과하지 않게)
            assertThat(chain).anySatisfy(e -> assertThat(e)
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("pocketbank.cursor.key"));
            if (!key.isEmpty()) {
                assertThat(chain).allSatisfy(e -> assertThat(String.valueOf(e.getMessage()))
                        .doesNotContain(key));
                // 바인딩 단계에서 실패하면 Spring 이 값을 BindException 에 담아 시작 실패 보고에 출력한다
                assertThat(chain).allSatisfy(e -> {
                    if (e instanceof BindException bind && bind.getProperty() != null) {
                        assertThat(String.valueOf(bind.getProperty().getValue()))
                                .doesNotContain(key);
                    }
                });
            }
        });
    }

    @Test
    void 키가_올바르면_코덱이_뜬다() {
        runner.withPropertyValues("pocketbank.cursor.key=" + KEY)
                .run(context -> assertThat(context).hasSingleBean(CursorCodec.class));
    }

    @Test
    void 설정을_출력해도_키가_보이지_않는다() {
        assertThat(new CursorProperties(KEY).toString()).doesNotContain(KEY);
    }

    private static List<Throwable> causes(Throwable failure) {
        List<Throwable> chain = new ArrayList<>();
        for (Throwable e = failure; e != null && !chain.contains(e); e = e.getCause()) {
            chain.add(e);
        }
        return chain;
    }

    private static String urlBase64(byte[] raw) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
    }

    private static void assertInvalid(ThrowingCallable call) {
        assertRejected(call, ErrorCode.INVALID_CURSOR);
    }
}
