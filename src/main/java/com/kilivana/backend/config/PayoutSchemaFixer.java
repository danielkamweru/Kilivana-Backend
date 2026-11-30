package com.kilivana.backend.config;

import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Makes the payout schema support a per-request farmer M-Pesa destination.
 * Existing payout rows keep their saved payout-account reference unchanged.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class PayoutSchemaFixer {

    private final JdbcTemplate jdbc;

    @PostConstruct
    public void fix() {
        execute("ALTER TABLE public.seller_payouts "
                        + "ADD COLUMN IF NOT EXISTS mpesa_phone VARCHAR(15)",
                "Ensured seller_payouts.mpesa_phone exists");
        execute("ALTER TABLE public.seller_payouts "
                        + "ALTER COLUMN payout_account_id DROP NOT NULL",
                "Allowed farmer payouts without a saved payout account");
    }

    private void execute(String sql, String description) {
        try {
            jdbc.execute(sql);
            log.info(description);
        } catch (Exception e) {
            log.warn("{}: {}", description, e.getMessage());
        }
    }
}
