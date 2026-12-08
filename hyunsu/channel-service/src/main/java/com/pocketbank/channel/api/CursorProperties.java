package com.pocketbank.channel.api;

import java.util.Base64;
import org.springframework.boot.context.properties.ConfigurationProperties;

// 거래 내역 커서 암호화 키(환경변수 POCKETBANK_CURSOR_KEY). 앱 시작 때 검사하고, 예외 메시지에 키 값을 싣지 않는다
@ConfigurationProperties(prefix = "pocketbank.cursor")
record CursorProperties(String key) {

    private static final int KEY_BYTES = 32; // AES-256

    CursorProperties {
        if (key == null || key.isBlank()) {
            throw new IllegalArgumentException("pocketbank.cursor.key is required (POCKETBANK_CURSOR_KEY)");
        }
        int length;
        try {
            length = Base64.getDecoder().decode(key).length;
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("pocketbank.cursor.key must be Base64");
        }
        if (length != KEY_BYTES) {
            throw new IllegalArgumentException("pocketbank.cursor.key must be " + KEY_BYTES + " bytes, was " + length);
        }
    }

    byte[] keyBytes() {
        return Base64.getDecoder().decode(key);
    }

    // record 기본 toString 은 키를 그대로 출력한다. 로그에 키가 새지 않게 덮는다
    @Override
    public String toString() {
        return "CursorProperties[key=****]";
    }
}
