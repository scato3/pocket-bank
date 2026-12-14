package com.pocketbank.transfer;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verify;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.pocketbank.TestcontainersConfiguration;
import java.time.LocalDate;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.batch.core.BatchStatus;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

// 대사 작업이 설정한 크기 상한으로 정산 파일을 받는지 본다
@SpringBootTest(properties = "pocketbank.settlement-reconciliation.max-file-size=100B")
@Import(TestcontainersConfiguration.class)
class SettlementFileSizeLimitTest {

    @RegisterExtension
    static WireMockExtension bank = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort())
            .build();

    @DynamicPropertySource
    static void bankUrl(DynamicPropertyRegistry registry) {
        registry.add("pocketbank.external-bank.base-url", bank::baseUrl);
    }

    @Autowired
    SettlementReconciliation reconciliation;

    @Autowired
    JdbcClient jdbcClient;

    @MockitoBean
    InterbankAlerts alerts;

    @Test
    void 상한보다_큰_정산_파일은_싣지_않고_실패한다() {
        LocalDate date = LocalDate.of(1999, 1, 1);
        UUID first = UUID.fromString("00000000-0000-0000-0000-000000000001");
        UUID second = UUID.fromString("00000000-0000-0000-0000-000000000002");
        // 정상 규격이지만 100바이트를 넘는다
        String file = "H," + date + "\nD," + first + ",700\nD," + second + ",700\nT,2,1400\n";
        bank.stubFor(get("/settlements/" + date).willReturn(aResponse().withBody(file)));

        assertThat(reconciliation.reconcile(date)).isEqualTo(BatchStatus.FAILED);
        assertThat(jdbcClient
                        .sql("SELECT count(*) FROM settlement_lines WHERE settlement_date = ?")
                        .param(date)
                        .query(Integer.class)
                        .single())
                .isZero();
        verify(alerts).reportSettlementFailed();
    }
}
