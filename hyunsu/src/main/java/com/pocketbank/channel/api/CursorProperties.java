package com.pocketbank.channel.api;

import java.util.Arrays;
import java.util.Base64;
import org.springframework.boot.context.properties.ConfigurationProperties;

// 거래 내역 커서 암호화 키. 소스에 두지 않고 환경변수 POCKETBANK_CURSOR_KEY(로컬은 .env)로 준다(application.yml)
// 키가 틀리면 첫 요청이 아니라 앱 시작 때 실패하게 생성자에서 검사한다. 예외 메시지에 키 값을 싣지 않는다
// (확인: 시작 실패의 원인 사슬과 바인딩 오류 어디에도 키 값이 없다. CursorCodecTest)
@ConfigurationProperties(prefix = "pocketbank.cursor")
record CursorProperties(String key) {

    private static final int KEY_BYTES = 32; // AES-256

    CursorProperties {
        if (key == null || key.isBlank()) {
            throw new IllegalArgumentException("pocketbank.cursor.key is required (POCKETBANK_CURSOR_KEY)");
        }
        byte[] decoded;
        try {
            decoded = Base64.getDecoder().decode(key);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("pocketbank.cursor.key must be Base64");
        }
        int length = decoded.length;
        // 검사하려고 푼 사본은 바로 지운다. 설정 문자열(이 필드와 Spring Environment)·keyBytes() 결과·SecretKeySpec 등
        // 다른 사본이 남으므로 키를 메모리에서 없애지는 못하고, 남는 사본을 하나 줄이는 정도다
        Arrays.fill(decoded, (byte) 0);
        if (length != KEY_BYTES) {
            throw new IllegalArgumentException("pocketbank.cursor.key must be " + KEY_BYTES + " bytes, was " + length);
        }
    }

    byte[] keyBytes() {
        return Base64.getDecoder().decode(key);
    }

    // record 의 기본 toString 은 모든 필드를 출력한다
    @Override
    public String toString() {
        return "CursorProperties[key=****]";
    }
}
