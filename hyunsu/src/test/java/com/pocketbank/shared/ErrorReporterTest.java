package com.pocketbank.shared;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.entry;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import io.sentry.IScopes;
import io.sentry.Scope;
import io.sentry.ScopeCallback;
import io.sentry.SentryOptions;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

// Sentry 전역 SDK 를 쓰지 않고 IScopes 를 바꿔 끼운다. 그래서 sentryTest 가 아니라 기본 test 작업에서 돈다
class ErrorReporterTest {

    @Test
    void 넘겨받은_추적_ID를_태그로_붙인다() {
        IScopes scopes = mock(IScopes.class);

        new ErrorReporter(scopes).reportHttpUnexpected(new IllegalStateException(), "trace-1");

        ArgumentCaptor<ScopeCallback> callback = ArgumentCaptor.forClass(ScopeCallback.class);
        verify(scopes).captureException(any(IllegalStateException.class), callback.capture());
        Scope scope = new Scope(new SentryOptions());
        callback.getValue().run(scope);
        assertThat(scope.getTags()).containsOnly(entry("traceId", "trace-1"));
    }
}
