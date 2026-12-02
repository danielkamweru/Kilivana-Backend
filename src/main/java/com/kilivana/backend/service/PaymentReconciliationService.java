package com.kilivana.backend.service;

import com.kilivana.backend.common.enums.DeliveryStatus;
import com.kilivana.backend.common.enums.PaymentStatus;
import com.kilivana.backend.config.DarajaProperties;
import com.kilivana.backend.ecommerce.entity.Payment;
import com.kilivana.backend.ecommerce.repository.PaymentRepository;
import com.kilivana.backend.finance.service.FulfilmentWalletService;
import com.kilivana.backend.finance.service.PaymentAllocationService;
import com.kilivana.backend.finance.service.SellerWalletService;
import com.kilivana.backend.logistics.entity.LogisticsJob;
import com.kilivana.backend.logistics.fulfilment.entity.SellerFulfilment;
import com.kilivana.backend.logistics.fulfilment.enums.FulfilmentStatus;
import com.kilivana.backend.logistics.fulfilment.repository.SellerFulfilmentRepository;
import com.kilivana.backend.logistics.repository.LogisticsJobRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/**
 * Scheduled reconciliation for M-PESA STK Push payments that remain PENDING.
 *
 * <p>Safaricom callbacks can be lost, delayed, or fail to reach the backend.
 * This job polls Safaricom's STK Push Query API for payments that have been
 * PENDING long enough that their callback should have arrived, and updates
 * their status based on the confirmed transaction result.
 *
 * <p>Payments that remain PENDING past the configured {@code
 * app.daraja.pending-timeout-minutes} deadline without a resolvable callback
 * are marked FAILED locally. For pre-order payments (no order yet) this
 * guarantees no order is ever created; for payments linked to an order, the
 * order's payment status is synced to FAILED.
 *
 * <p>Runs every 10 minutes by default. Only payments older than 10 minutes
 * are reconciled, to avoid racing with an in-flight callback.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PaymentReconciliationService {

    private static final long RECONCILIATION_MIN_AGE_MINUTES = 2;

    private final PaymentRepository paymentRepository;
    private final DarajaService darajaService;
    private final DarajaCallbackService callbackService;
    private final DarajaProperties darajaProperties;
    private final PaymentAllocationService paymentAllocationService;
    private final LogisticsJobRepository logisticsJobRepository;
    private final SellerFulfilmentRepository fulfilmentRepository;
    private final FulfilmentWalletService fulfilmentWalletService;
    private final SellerWalletService sellerWalletService;

    /**
     * Reconciles all PENDING payments that are older than the minimum age and
     * have a Daraja CheckoutRequestID. Queries Safaricom for each one and
     * updates the payment status based on the confirmed result. Payments older
     * than the pending-timeout deadline that cannot be reconciled are marked
     * FAILED locally.
     */
    @Scheduled(fixedDelay = 120_000, initialDelay = 120_000)
    public void reconcilePendingPayments() {
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime reconcileCutoff = now.minusMinutes(RECONCILIATION_MIN_AGE_MINUTES);
        LocalDateTime timeoutCutoff = now.minusMinutes(darajaProperties.getPendingTimeoutMinutes());

        List<Payment> pending = paymentRepository.findByStatus(PaymentStatus.PENDING)
                .stream()
                .filter(p -> p.getCheckoutRequestId() != null
                        && p.getCreatedAt() != null
                        && p.getCreatedAt().isBefore(reconcileCutoff))
                .toList();

        if (pending.isEmpty()) {
            return;
        }

        log.info("Reconciling {} PENDING payment(s) older than {} minutes",
                pending.size(), RECONCILIATION_MIN_AGE_MINUTES);

        for (Payment payment : pending) {
            String checkoutRequestId = payment.getCheckoutRequestId();
            if (checkoutRequestId == null) {
                continue;
            }

            boolean timedOut = payment.getCreatedAt().isBefore(timeoutCutoff);

            try {
                Map<String, Object> queryResult = darajaService.queryStkPush(checkoutRequestId);
                if (queryResult != null) {
                    callbackService.reconcileFromQuery(checkoutRequestId, queryResult);
                    // Safaricom responded but left the payment PENDING (e.g. unparseable result).
                    // If past the timeout deadline, fail it locally so no order is created.
                    Payment refreshed = paymentRepository.findByCheckoutRequestId(checkoutRequestId).orElse(null);
                    if (refreshed != null && refreshed.getStatus() == PaymentStatus.PENDING && timedOut) {
                        callbackService.timeoutPayment(refreshed.getId());
                    }
                } else if (timedOut) {
                    // Safaricom unreachable and past the deadline: mark FAILED locally.
                    callbackService.timeoutPayment(payment.getId());
                } else {
                    log.warn("Could not query STK Push status for CheckoutRequestID={}; will retry on next cycle",
                            checkoutRequestId);
                }
            } catch (Exception e) {
                log.error("Error reconciling CheckoutRequestID={}: {}", checkoutRequestId, e.getMessage(), e);
                if (timedOut) {
                    callbackService.timeoutPayment(payment.getId());
                }
            }
        }
    }

    /**
     * Recovers wallet allocations for successful payments that were confirmed but
     * failed to allocate seller credits. Runs every 15 minutes.
     *
     * <p>This handles cases where the Daraja callback succeeded and marked
     * the payment PAID, but the after-commit allocation (via
     * {@link DarajaCallbackService#allocateAfterCommit}) threw an exception
     * that was caught and logged without retry.
     */
    @Scheduled(fixedDelay = 900_000, initialDelay = 60_000) // Every 15 min, start after 1 min
    public void recoverMissingAllocations() {
        List<Long> paymentIds = paymentAllocationService.findPaymentsWithMissingAllocations();
        if (paymentIds.isEmpty()) {
            log.info("Recovery: no successful payments have missing wallet allocations");
            return;
        }

        log.info("Recovery: found {} successful payment(s) with missing wallet allocations", paymentIds.size());

        for (Long paymentId : paymentIds) {
            try {
                paymentAllocationService.retryAllocation(paymentId);
            } catch (Exception e) {
                log.error("Recovery allocation failed for payment {}: {}", paymentId, e.getMessage(), e);
                // Continue with other payments
            }
        }
    }

    /**
     * Reconciles wallet credits for completed deliveries where the seller's earnings
     * were not released to available balance. Runs every 15 minutes.
     *
     * <p>This handles edge cases where:
     * <ul>
     *   <li>The delivery was completed but the transaction was rolled back before wallet release</li>
     *   <li>The fulfilment was marked collected but the wallet release failed silently</li>
     *   <li>Legacy orders completed before the wallet release logic was added</li>
     * </ul>
     */
    @Scheduled(fixedDelay = 900_000, initialDelay = 300_000) // Every 15 min, start after 5 min
    @Transactional
    public void reconcileDeliveryWalletCredits() {
        // Find all logistics jobs that are DELIVERED but whose fulfilments have pending credits
        List<LogisticsJob> deliveredJobs = logisticsJobRepository.findByStatus(DeliveryStatus.DELIVERED);
        if (deliveredJobs.isEmpty()) {
            return;
        }

        int fixedCount = 0;
        for (LogisticsJob job : deliveredJobs) {
            try {
                List<SellerFulfilment> fulfilments;
                if (job.getSellerId() != null) {
                    fulfilments = fulfilmentRepository.findByOrderIdAndSellerId(job.getOrderId(), job.getSellerId())
                            .map(List::of)
                            .orElseGet(() -> fulfilmentRepository.findByOrderId(job.getOrderId()));
                } else {
                    fulfilments = fulfilmentRepository.findByOrderId(job.getOrderId());
                }

                for (SellerFulfilment fulfilment : fulfilments) {
                    // Only process COLLECTED fulfilments that have pending credits but no release
                    if (fulfilment.getStatus() == FulfilmentStatus.COLLECTED) {
                        boolean hasRelease = sellerWalletService.hasReleaseTransaction(fulfilment.getId());
                        if (!hasRelease) {
                            BigDecimal pending = sellerWalletService.getPendingAmountForFulfilment(fulfilment.getId());
                            if (pending != null && pending.compareTo(BigDecimal.ZERO) > 0) {
                                fulfilmentWalletService.onFulfilmentDelivered(fulfilment.getId(), 1L); // system user
                                fixedCount++;
                                log.info("Reconciliation: released wallet credit for fulfilment {} (job {})",
                                        fulfilment.getId(), job.getId());
                            }
                        }
                    }
                }
            } catch (Exception e) {
                log.error("Reconciliation failed for job {}: {}", job.getId(), e.getMessage(), e);
            }
        }

        if (fixedCount > 0) {
            log.info("Reconciliation: fixed {} missing wallet credit(s) for delivered jobs", fixedCount);
        }
    }
}
