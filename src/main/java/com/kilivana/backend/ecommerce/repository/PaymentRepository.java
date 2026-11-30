package com.kilivana.backend.ecommerce.repository;

import com.kilivana.backend.common.enums.PaymentStatus;
import com.kilivana.backend.ecommerce.entity.Payment;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

@Repository
public interface PaymentRepository extends JpaRepository<Payment, Long> {

    List<Payment> findByOrderId(Long orderId);

    /** Finds a payment by the provider's transaction reference (e.g. M-Pesa confirmation code). */
    Optional<Payment> findByReference(String reference);

    List<Payment> findByStatus(PaymentStatus status);

    /** Successful payments remain eligible for wallet-allocation recovery even
     * after an order advances from PAID through HELD to SETTLED. */
    List<Payment> findByStatusIn(List<PaymentStatus> statuses);

    /** Finds a payment by the Daraja CheckoutRequestID (primary key for callback reconciliation). */
    Optional<Payment> findByCheckoutRequestId(String checkoutRequestId);

    /** Finds a payment by the Daraja MerchantRequestID (fallback for callback reconciliation). */
    Optional<Payment> findByMerchantRequestId(String merchantRequestId);
}
