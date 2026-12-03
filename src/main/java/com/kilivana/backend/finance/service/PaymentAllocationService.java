package com.kilivana.backend.finance.service;

import com.kilivana.backend.admin.service.PlatformSettingService;
import com.kilivana.backend.common.enums.PaymentStatus;
import com.kilivana.backend.common.exception.BadRequestException;
import com.kilivana.backend.common.exception.ResourceNotFoundException;
import com.kilivana.backend.ecommerce.entity.Order;
import com.kilivana.backend.ecommerce.entity.OrderItem;
import com.kilivana.backend.ecommerce.entity.Payment;
import com.kilivana.backend.ecommerce.repository.OrderItemRepository;
import com.kilivana.backend.ecommerce.repository.OrderRepository;
import com.kilivana.backend.ecommerce.repository.PaymentRepository;
import com.kilivana.backend.logistics.fulfilment.entity.SellerFulfilment;
import com.kilivana.backend.logistics.fulfilment.enums.FulfilmentStatus;
import com.kilivana.backend.logistics.fulfilment.repository.SellerFulfilmentRepository;
import com.kilivana.backend.logistics.entity.LogisticsJob;
import com.kilivana.backend.logistics.repository.LogisticsJobRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Service for allocating successful buyer payments to seller wallets.
 * Calculates commission, creates wallet credits, and posts ledger entries.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PaymentAllocationService {

    private final PaymentRepository paymentRepository;
    private final OrderRepository orderRepository;
    private final OrderItemRepository orderItemRepository;
    private final SellerFulfilmentRepository fulfilmentRepository;
    private final LogisticsJobRepository logisticsJobRepository;
    private final SellerWalletService walletService;
    private final FinancialLedgerService ledgerService;
    private final PlatformSettingService platformSettingService;
    private final SettlementService settlementService;

    /**
     * Allocates a successful payment to seller wallets.
     * Called after payment callback confirms PAID status.
     */
    @Transactional
    public void allocatePayment(Long paymentId) {
        Payment payment = paymentRepository.findById(paymentId)
                .orElseThrow(() -> new ResourceNotFoundException("Payment", paymentId));

        if (!isSuccessfulForAllocation(payment.getStatus())) {
            throw new BadRequestException("Payment " + paymentId
                    + " does not have a successful status: " + payment.getStatus());
        }

        // Check if already allocated
        if (payment.getOrderId() != null) {
            // The payment may have originated from a checkout quote, but is now
            // linked to an order. Check its fulfilments before creating any
            // wallet or platform-revenue entries again.
            List<SellerFulfilment> fulfilments = fulfilmentRepository.findByOrderId(payment.getOrderId());
            if (fulfilments.isEmpty()) {
                log.warn("No fulfilments found for order {}; cannot allocate payment {}", payment.getOrderId(), paymentId);
                return;
            }
            boolean alreadyAllocated = fulfilments.stream()
                    .allMatch(f -> walletService.hasSaleCredit(f.getId()));
            if (alreadyAllocated) {
                // A prior run may have credited the wallets before failing to
                // persist its settlement.  Recreate that missing part of the
                // workflow instead of treating the payment as fully complete.
                Order existingOrder = orderRepository.findById(payment.getOrderId())
                        .orElseThrow(() -> new ResourceNotFoundException("Order", payment.getOrderId()));
                ensurePendingSettlements(existingOrder, payment, fulfilments.stream()
                        .map(SellerFulfilment::getSellerId)
                        .collect(Collectors.toSet()));
                log.info("Payment {} already credited; ensured pending settlements", paymentId);
                return;
            }
        }

        Order order;
        if (payment.getOrderId() != null) {
            order = orderRepository.findById(payment.getOrderId())
                    .orElseThrow(() -> new ResourceNotFoundException("Order", payment.getOrderId()));
        } else if (payment.getQuoteId() != null) {
            // For quote-based payments, the order should have been created by the callback
            throw new BadRequestException("Quote-based payment allocation not yet supported - order must exist");
        } else {
            throw new BadRequestException("Payment has neither orderId nor quoteId");
        }

        // Get platform commission rate
        var settings = platformSettingService.getSettings();
        BigDecimal feeValue = settings.getPlatformFeeValue();
        String feeType = settings.getPlatformFeeType() != null ? settings.getPlatformFeeType() : "PERCENTAGE";

        // Get order items grouped by seller
        List<OrderItem> items = orderItemRepository.findByOrderId(order.getId());
        if (items.isEmpty()) {
            throw new BadRequestException("Order " + order.getId() + " has no items");
        }

        Map<Long, List<OrderItem>> itemsBySeller = items.stream()
                .collect(Collectors.groupingBy(OrderItem::getSellerId));

        // Get fulfilments for this order
        List<SellerFulfilment> fulfilments = fulfilmentRepository.findByOrderId(order.getId());
        Map<Long, SellerFulfilment> fulfilmentBySeller = fulfilments.stream()
                .collect(Collectors.toMap(SellerFulfilment::getSellerId, f -> f));

        // Delivery is a platform charge. It is not seller earnings and is
        // recognized immediately once the buyer payment is confirmed.
        BigDecimal deliveryFee = order.getDeliveryFee();

        for (Map.Entry<Long, List<OrderItem>> entry : itemsBySeller.entrySet()) {
            Long sellerId = entry.getKey();
            List<OrderItem> sellerItems = entry.getValue();

            BigDecimal sellerSubtotal = sellerItems.stream()
                    .map(OrderItem::getSubtotal)
                    .reduce(BigDecimal.ZERO, BigDecimal::add);

            BigDecimal sellerGrossTotal = sellerSubtotal;

            // Calculate commission on product subtotal only (not delivery)
            BigDecimal commissionAmount;
            if ("FIXED".equals(feeType)) {
                commissionAmount = feeValue.setScale(2, RoundingMode.HALF_UP);
            } else {
                commissionAmount = sellerSubtotal
                        .multiply(feeValue.divide(new BigDecimal("100"), 4, RoundingMode.HALF_UP))
                        .setScale(2, RoundingMode.HALF_UP);
            }

            // Sellers receive product earnings less platform commission. The
            // KES 1 delivery fee remains platform revenue.
            BigDecimal netEarnings = sellerSubtotal.subtract(commissionAmount)
                    .setScale(2, RoundingMode.HALF_UP);

            SellerFulfilment fulfilment = fulfilmentBySeller.get(sellerId);
            if (fulfilment == null) {
                throw new BadRequestException("No fulfilment found for seller " + sellerId + " in order " + order.getId());
            }

            // A recovery run may encounter an order for which some seller
            // fulfilments were already credited before a previous allocation
            // attempt failed.  Do not call creditSale for those fulfilments:
            // it correctly rejects duplicate credits, but that rejection used
            // to roll back the credits still missing from this same payment.
            if (walletService.hasSaleCredit(fulfilment.getId())) {
                log.info("Skipping already credited fulfilment {} while allocating payment {}",
                        fulfilment.getId(), paymentId);
                continue;
            }

            // Update fulfilment with calculated amounts
            fulfilment.setSellerSubtotal(sellerGrossTotal);
            fulfilmentRepository.save(fulfilment);

            String reference = "SALE-" + UUID.randomUUID().toString().substring(0, 12).toUpperCase();
            String description = String.format("Order %s (Fulfilment %d): subtotal=%s, commission=%s, net=%s",
                    order.getCode(), fulfilment.getId(), sellerSubtotal, commissionAmount, netEarnings);

            // Credit seller wallet (pending until delivery)
            walletService.creditSale(
                    sellerId,
                    order.getId(),
                    fulfilment.getId(),
                    sellerGrossTotal,
                    commissionAmount,
                    netEarnings,
                    reference,
                    description
            );

            log.info("Allocated payment {} to seller {}: gross={}, commission={}, net={}",
                    paymentId, sellerId, sellerGrossTotal, commissionAmount, netEarnings);
        }

        // Keep the wallet credit and its delivery settlement in one transaction.
        // Silently swallowing a settlement insert failure leaves money pending
        // with no record that can release it at delivery.
        ensurePendingSettlements(order, payment, itemsBySeller.keySet());

        if (deliveryFee != null && deliveryFee.compareTo(BigDecimal.ZERO) > 0) {
            ledgerService.postSimpleJournalEntry(
                    "DELIVERY_FEE",
                    payment.getId(),
                    "Delivery fee collected for order " + order.getCode(),
                    order.getBuyerId(),
                    ledgerService.getOrCreatePlatformAccount(
                            com.kilivana.backend.finance.enums.LedgerAccountType.PAYMENT_CLEARING).getId(),
                    ledgerService.getOrCreatePlatformAccount(
                            com.kilivana.backend.finance.enums.LedgerAccountType.OTHER_PLATFORM_REVENUE).getId(),
                    deliveryFee,
                    "KES " + deliveryFee + " delivery fee"
            );
        }

        // Verify total allocation matches payment amount (within rounding)
        BigDecimal totalAllocated = itemsBySeller.values().stream()
                .flatMap(List::stream)
                .map(OrderItem::getSubtotal)
                .reduce(BigDecimal.ZERO, BigDecimal::add)
                .add(deliveryFee);

        if (totalAllocated.subtract(payment.getAmount()).abs().compareTo(new BigDecimal("0.02")) > 0) {
            log.warn("Payment allocation mismatch: payment={}, allocated={}, diff={}",
                    payment.getAmount(), totalAllocated, payment.getAmount().subtract(totalAllocated));
        }
    }

    private void ensurePendingSettlements(Order order, Payment payment, java.util.Set<Long> sellerIds) {
        for (Long sellerId : sellerIds) {
            LogisticsJob logisticsJob = logisticsJobRepository.findByOrderIdAndSellerId(order.getId(), sellerId).stream()
                    .filter(job -> job.getDriverId() != null)
                    .findFirst()
                    .orElse(null);
            if (logisticsJob == null) {
                continue;
            }

            settlementService.createPendingSettlementForLogisticsJob(
                    logisticsJob.getId(), payment.getId(), order.getBuyerId());
            log.info("Ensured pending settlement for logistics job {} order {}",
                    logisticsJob.getId(), order.getId());
        }
    }

    /**
     * Checks if a seller fulfilment has already been credited.
     */
    @Transactional(readOnly = true)
    public boolean hasSaleCredit(Long sellerFulfilmentId) {
        return walletService.hasSaleCredit(sellerFulfilmentId);
    }

    /**
     * Idempotent recovery method to retry wallet allocation for a successful payment.
     * Can be safely called multiple times - will skip already-allocated fulfilments.
     * Returns true if allocation was performed (or already complete), false if payment
     * cannot be allocated (e.g., not PAID, no order, no fulfilments).
     */
    @Transactional
    public boolean retryAllocation(Long paymentId) {
        Payment payment = paymentRepository.findById(paymentId)
                .orElseThrow(() -> new ResourceNotFoundException("Payment", paymentId));

        if (!isSuccessfulForAllocation(payment.getStatus())) {
            log.info("Payment {} is not successful ({}), skipping recovery allocation",
                    paymentId, payment.getStatus());
            return false;
        }

        if (payment.getOrderId() == null) {
            log.warn("Payment {} has no orderId, cannot allocate", paymentId);
            return false;
        }

        List<SellerFulfilment> fulfilments = fulfilmentRepository.findByOrderId(payment.getOrderId());
        if (fulfilments.isEmpty()) {
            log.warn("No fulfilments found for order {}; cannot allocate payment {}", payment.getOrderId(), paymentId);
            return false;
        }

        // Check if any fulfilment is missing allocation
        boolean anyMissing = fulfilments.stream()
                .anyMatch(f -> !walletService.hasSaleCredit(f.getId()));

        if (!anyMissing) {
            log.info("Payment {} already fully allocated to all sellers", paymentId);
            return true;
        }

        log.info("Recovery allocation for payment {}: {} of {} fulfilments missing credits",
                paymentId, 
                fulfilments.stream().filter(f -> !walletService.hasSaleCredit(f.getId())).count(),
                fulfilments.size());

        // Perform allocation - the allocatePayment method handles idempotency per fulfilment
        allocatePayment(paymentId);
        return true;
    }

    /**
     * Finds all successful payments that have missing wallet allocations.
     * Useful for batch recovery operations.
     */
    @Transactional(readOnly = true)
    public List<Long> findPaymentsWithMissingAllocations() {
        List<Payment> successfulPayments = paymentRepository.findByStatusIn(List.of(
                PaymentStatus.PAID, PaymentStatus.HELD, PaymentStatus.SETTLED));
        return successfulPayments.stream()
                .filter(p -> p.getOrderId() != null)
                .filter(p -> {
                    List<SellerFulfilment> fulfilments = fulfilmentRepository.findByOrderId(p.getOrderId());
                    if (fulfilments.isEmpty()) {
                        return true; // Missing fulfilments = missing allocation
                    }
                    return fulfilments.stream().anyMatch(f -> !walletService.hasSaleCredit(f.getId()));
                })
                .map(Payment::getId)
                .toList();
    }

    private static boolean isSuccessfulForAllocation(PaymentStatus status) {
        return status == PaymentStatus.PAID
                || status == PaymentStatus.HELD
                || status == PaymentStatus.SETTLED;
    }

    /**
     * Allocates payment for an order directly. Useful when payment was confirmed
     * but allocation failed or was skipped.
     * @param orderId the order to allocate
     * @return true if allocation was performed or already complete
     */
    @Transactional
    public boolean allocateForOrder(Long orderId) {
        // Find a successful payment for this order
        List<Payment> payments = paymentRepository.findByOrderId(orderId);
        Payment successfulPayment = payments.stream()
                .filter(p -> isSuccessfulForAllocation(p.getStatus()))
                .findFirst()
                .orElse(null);

        if (successfulPayment == null) {
            log.warn("No successful payment found for order {}", orderId);
            return false;
        }

        return retryAllocation(successfulPayment.getId());
    }
}
