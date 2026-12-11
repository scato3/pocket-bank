package com.pocketbank.transfer;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import java.nio.file.Path;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.util.unit.DataSize;
import org.springframework.validation.annotation.Validated;

// workDir: 내려받은 정산 파일을 작업 하나 동안 두는 곳. 이 작업만 쓴다(작업이 끝나면 settlement-* 를 지운다)
// lookbackDays: 어제부터 이만큼 거슬러 끝나지 않은 정산일을 다시 돌린다. 상대 은행이나 이 서비스가 하루 넘게 멈춰도 놓치지 않는다
// maxFileSize: 이보다 큰 응답은 받다가 끊는다. 상한이 없으면 잘못된 응답이 디스크를 채운다
@Validated
@ConfigurationProperties(prefix = "pocketbank.settlement-reconciliation")
record SettlementReconciliationProperties(
        @NotNull Path workDir,
        @Min(1) int lookbackDays,
        @NotNull DataSize maxFileSize) {}
