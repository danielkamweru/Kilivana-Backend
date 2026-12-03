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
        completeHistoricalApprovedDemoPayouts();
    }

    /**
     * Finalizes approvals made before demo mode treated approval as payment.
     * The DO block is idempotent because it handles only APPROVED payouts.
     */
    private void completeHistoricalApprovedDemoPayouts() {
        execute("""
                DO $$
                DECLARE payout RECORD; demo_reference TEXT; payable_account_id BIGINT; settled_funds_account_id BIGINT; journal_id BIGINT;
                BEGIN
                  FOR payout IN
                    SELECT p.*, w.pending_balance, w.available_balance, w.processing_balance
                    FROM public.seller_payouts p
                    JOIN public.seller_wallets w ON w.id = p.wallet_id AND w.seller_id = p.seller_id
                    WHERE p.status = 'APPROVED'
                    ORDER BY p.id FOR UPDATE OF p, w
                  LOOP
                    IF payout.processing_balance < payout.amount THEN
                      RAISE EXCEPTION 'Cannot finalize approved payout %: processing balance is below payout amount', payout.id;
                    END IF;
                    demo_reference := 'DEMO-PAYOUT-' || payout.id;
                    UPDATE public.seller_wallets
                    SET processing_balance = processing_balance - payout.amount,
                        total_paid = total_paid + payout.amount, updated_at = now()
                    WHERE id = payout.wallet_id;
                    INSERT INTO public.wallet_transactions (wallet_id, seller_id, transaction_type, amount, status, reference, description, balance_after, pending_balance_after, available_balance_after, processing_balance_after)
                    VALUES (payout.wallet_id, payout.seller_id, 'WITHDRAWAL_SUCCESS', payout.amount, 'COMPLETED', 'DEMO-WDC-' || payout.id, 'Historical approved withdrawal finalized as a demo payout', payout.pending_balance + payout.available_balance + payout.processing_balance - payout.amount, payout.pending_balance, payout.available_balance, payout.processing_balance - payout.amount);
                    INSERT INTO public.ledger_accounts (account_type, seller_id, name, balance, active, description)
                    VALUES ('SELLER_PAYABLES', payout.seller_id, 'Payable', 0, true, 'Amounts owed to seller')
                    ON CONFLICT (account_type, seller_id) DO NOTHING;
                    INSERT INTO public.ledger_accounts (account_type, seller_id, name, balance, active, description)
                    SELECT 'SETTLED_FUNDS', NULL, 'Settled Funds', 0, true, 'Funds paid out to sellers'
                    WHERE NOT EXISTS (SELECT 1 FROM public.ledger_accounts WHERE account_type = 'SETTLED_FUNDS' AND seller_id IS NULL);
                    SELECT id INTO payable_account_id FROM public.ledger_accounts WHERE account_type = 'SELLER_PAYABLES' AND seller_id = payout.seller_id;
                    SELECT id INTO settled_funds_account_id FROM public.ledger_accounts WHERE account_type = 'SETTLED_FUNDS' AND seller_id IS NULL;
                    INSERT INTO public.journal_entries (reference, entry_date, description, source_type, source_id, created_by, posted, posted_at)
                    VALUES ('DEMO-JE-PAYOUT-' || payout.id, now(), 'Historical approved demo payout ' || payout.id, 'PAYOUT', payout.id, COALESCE(payout.approved_by, payout.seller_id), true, now())
                    RETURNING id INTO journal_id;
                    INSERT INTO public.journal_lines (journal_entry_id, account_id, account_type, seller_id, debit_amount, credit_amount, description)
                    VALUES (journal_id, payable_account_id, 'SELLER_PAYABLES', payout.seller_id, payout.amount, 0, 'Demo payout: ' || demo_reference),
                           (journal_id, settled_funds_account_id, 'SETTLED_FUNDS', NULL, 0, payout.amount, 'Demo payout: ' || demo_reference);
                    UPDATE public.ledger_accounts SET balance = balance - payout.amount, updated_at = now()
                    WHERE id IN (payable_account_id, settled_funds_account_id);
                    UPDATE public.seller_payouts
                    SET status = 'PAID', provider_reference = demo_reference, provider_result_code = 0,
                        provider_result_desc = 'Historical approved payout finalized in demo mode; no M-Pesa transfer was sent',
                        mpesa_receipt_number = demo_reference, paid_at = COALESCE(approved_at, now()), updated_at = now()
                    WHERE id = payout.id;
                    INSERT INTO public.financial_audit_logs (actor_id, action, entity_type, entity_id, description)
                    VALUES (payout.approved_by, 'PAYOUT_APPROVED_AND_COMPLETED_DEMO', 'SellerPayout', payout.id,
                            'Historical approved withdrawal finalized as demo-paid; reference=' || demo_reference);
                  END LOOP;
                END $$
                """, "Finalized historical approved payouts in demo mode");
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
