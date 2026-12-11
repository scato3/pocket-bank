package com.pocketbank.transfer;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.UUID;

record SettlementLine(LocalDate settlementDate, UUID requestId, BigDecimal amount) {}
