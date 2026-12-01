package org.apache.coyote;

import java.util.concurrent.atomic.AtomicBoolean;

// 테스트 전용 도우미. Tomcat 의 coyote Response 는 연결 훅(setHook)이 패키지 전용이라 같은 패키지에 둔다
// 훅이 없으면 "입출력 가능?"(IS_IO_ALLOWED)이 늘 거짓이라, 오류 밸브가 어떤 조건이든 그 앞에서 건너뛰어 테스트가 아무것도 확인하지 못한다
public final class CoyoteTestSupport {

    private CoyoteTestSupport() {}

    public static void allowIo(Response response) {
        response.setHook((code, param) -> {
            if (code == ActionCode.IS_IO_ALLOWED) {
                ((AtomicBoolean) param).set(true);
            }
        });
    }
}
