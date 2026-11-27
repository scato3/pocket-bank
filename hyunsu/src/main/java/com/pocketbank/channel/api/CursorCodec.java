package com.pocketbank.channel.api;

import com.pocketbank.shared.BusinessException;
import com.pocketbank.shared.ErrorCode;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import javax.crypto.AEADBadTagException;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Component;

// 거래 내역 커서(계정계의 원장 줄 id)를 밖에 내보낼 불투명한 문자열로 바꾼다
// 줄 id 는 은행 전체에서 늘어나는 번호라 그대로 내보내면 쪽 사이 간격으로 전체 거래량을 짐작할 수 있다
// 모양: Base64URL(버전 1바이트 | nonce 12바이트 | AES-256-GCM(줄 id 8바이트) + 인증 태그 16바이트)
// AAD 에 버전과 계좌번호를 넣어, 다른 계좌에서 받은 커서는 복호화(태그 검사)에서 실패한다
// 암호화는 커서를 읽거나 고치지 못하게 할 뿐 인증·인가를 대신하지 않는다. 남의 계좌 내역을 막는 일은 레슨 22
@Component
@EnableConfigurationProperties(CursorProperties.class)
class CursorCodec {

    // 키를 바꿀 때 이 값을 올리고 이전 키를 잠시 함께 두어 이전 커서도 읽는다(레슨 7 문서의 키 교체 절차)
    private static final byte VERSION = 1;
    private static final int NONCE_BYTES = 12;
    private static final int TAG_BITS = 128;
    private static final int PLAIN_BYTES = Long.BYTES;
    private static final int CURSOR_BYTES = 1 + NONCE_BYTES + PLAIN_BYTES + TAG_BITS / 8;
    private static final Base64.Encoder ENCODER = Base64.getUrlEncoder().withoutPadding();

    private final SecretKeySpec key;
    private final SecureRandom random = new SecureRandom();

    CursorCodec(CursorProperties properties) {
        this.key = new SecretKeySpec(properties.keyBytes(), "AES");
    }

    String encode(String accountNumber, long lineId) {
        // 같은 키로 nonce 가 겹치면 GCM 은 평문 차이가 드러나고 인증이 깨진다. 매번 새로 뽑는다
        byte[] nonce = new byte[NONCE_BYTES];
        random.nextBytes(nonce);
        try {
            byte[] sealed = cipher(Cipher.ENCRYPT_MODE, VERSION, nonce, accountNumber)
                    .doFinal(ByteBuffer.allocate(PLAIN_BYTES).putLong(lineId).array());
            return ENCODER.encodeToString(ByteBuffer.allocate(CURSOR_BYTES)
                    .put(VERSION)
                    .put(nonce)
                    .put(sealed)
                    .array());
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("cursor encryption failed", e);
        }
    }

    // 위조·변조·형식 오류·다른 계좌·모르는 버전은 모두 같은 업무 오류다. 어느 것인지 알려 주면 위조에 힌트가 된다
    long decode(String accountNumber, String cursor) {
        if (cursor == null) {
            throw new BusinessException(ErrorCode.INVALID_CURSOR);
        }
        byte[] raw;
        try {
            raw = Base64.getUrlDecoder().decode(cursor);
        } catch (IllegalArgumentException e) {
            throw new BusinessException(ErrorCode.INVALID_CURSOR);
        }
        // 마지막 글자의 버려지는 비트만 다른 문자열도 같은 바이트로 풀린다. 우리가 만든 모양 하나만 받는다
        if (raw.length != CURSOR_BYTES
                || raw[0] != VERSION
                || !ENCODER.encodeToString(raw).equals(cursor)) {
            throw new BusinessException(ErrorCode.INVALID_CURSOR);
        }
        // 지금은 VERSION 과 같지만 AAD 에는 상수 대신 커서에서 읽은 값을 넣는다. 키를 교체해 두 버전을 받게 되면 이 값으로 키를 고른다
        byte version = raw[0];
        byte[] nonce = Arrays.copyOfRange(raw, 1, 1 + NONCE_BYTES);
        byte[] sealed = Arrays.copyOfRange(raw, 1 + NONCE_BYTES, raw.length);
        try {
            return ByteBuffer.wrap(cipher(Cipher.DECRYPT_MODE, version, nonce, accountNumber)
                            .doFinal(sealed))
                    .getLong();
        } catch (AEADBadTagException e) {
            throw new BusinessException(ErrorCode.INVALID_CURSOR);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("cursor decryption failed", e);
        }
    }

    // Cipher 는 스레드에 안전하지 않아 호출마다 만든다. AES/GCM 은 모든 JDK 가 지원해야 해서 만들기 실패는 서버 오류다
    private Cipher cipher(int mode, byte version, byte[] nonce, String accountNumber) throws GeneralSecurityException {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(mode, key, new GCMParameterSpec(TAG_BITS, nonce));
        cipher.updateAAD(new byte[] {version});
        cipher.updateAAD(accountNumber.getBytes(StandardCharsets.UTF_8));
        return cipher;
    }
}
