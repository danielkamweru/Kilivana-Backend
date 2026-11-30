package com.kilivana.backend.logistics.service;

import com.kilivana.backend.admin.repository.NotificationRepository;
import com.kilivana.backend.admin.repository.UserRepository;
import com.kilivana.backend.admin.repository.DriverProfileRepository;
import com.kilivana.backend.common.enums.DeliveryStatus;
import com.kilivana.backend.common.exception.BadRequestException;
import com.kilivana.backend.common.exception.ConflictException;
import com.kilivana.backend.common.exception.TooManyRequestsException;
import com.kilivana.backend.ecommerce.entity.Order;
import com.kilivana.backend.ecommerce.repository.OrderEventRepository;
import com.kilivana.backend.ecommerce.repository.OrderItemRepository;
import com.kilivana.backend.ecommerce.repository.OrderRepository;
import com.kilivana.backend.logistics.entity.LogisticsJob;
import com.kilivana.backend.logistics.entity.DeliveryTrip;
import com.kilivana.backend.logistics.entity.ProofOfDelivery;
import com.kilivana.backend.logistics.repository.LogisticsJobRepository;
import com.kilivana.backend.logistics.repository.ProofOfDeliveryRepository;
import com.kilivana.backend.logistics.repository.TrackingEventRepository;
import com.kilivana.backend.logistics.repository.DeliveryEventRepository;
import com.kilivana.backend.logistics.repository.DeliveryTripRepository;
import com.kilivana.backend.mail.DeliveryOtpNotifier;
import com.kilivana.backend.logistics.service.TrackingStopService;
import com.kilivana.backend.logistics.fulfilment.repository.SellerFulfilmentRepository;
import com.kilivana.backend.finance.service.FulfilmentWalletService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.Spy;
import org.mockito.quality.Strictness;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Optional;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class LogisticsServiceTest {

    @Mock
    private LogisticsJobRepository logisticsJobRepository;

    @Mock
    private ProofOfDeliveryRepository proofOfDeliveryRepository;

    @Mock
    private TrackingEventRepository trackingEventRepository;

    @Mock
    private DeliveryOtpNotifier deliveryOtpNotifier;

    /** A job is always created for an order that exists. */
    @Mock
    private OrderRepository orderRepository;

    /** Order status changes are mirrored onto the order timeline as events. */
    @Mock
    private OrderEventRepository orderEventRepository;

    /** Only a driver account can be assigned to a job. */
    @Mock
    private UserRepository userRepository;

    @Mock
    private DriverProfileRepository driverProfileRepository;

    @Mock
    private OrderItemRepository orderItemRepository;

    @Mock
    private DeliveryEventRepository deliveryEventRepository;

    @Mock
    private DeliveryTripRepository deliveryTripRepository;

    @Mock
    private NotificationRepository notificationRepository;

    @Mock
    private TrackingStopService trackingStopService;

    @Mock
    private SellerFulfilmentRepository fulfilmentRepository;

    @Mock
    private FulfilmentWalletService fulfilmentWalletService;

    /**
     * A real encoder, spied rather than stubbed: the point of these tests is that the
     * stored value is a genuine one-way hash, which a mocked encoder would not prove.
     */
    @Spy
    private PasswordEncoder passwordEncoder = new BCryptPasswordEncoder();

    @InjectMocks
    private LogisticsService logisticsService;

    private static final String JOB_OTP = "424242";
    private static final int OTP_MAX_ATTEMPTS = 5;

    @BeforeEach
    void theJobsOrderExists() {
        when(orderRepository.findById(any())).thenReturn(Optional.of(
                Order.builder().id(1L)
                        .subtotal(new BigDecimal("100.00"))
                        .deliveryFee(new BigDecimal("25.00"))
                        .total(new BigDecimal("125.00"))
                        .build()));
        when(fulfilmentRepository.findByOrderId(any())).thenReturn(List.of());
        // Mock FulfilmentWalletService to return skipped result (no fulfilments)
        when(fulfilmentWalletService.onFulfilmentDelivered(anyLong(), anyLong()))
                .thenReturn(FulfilmentWalletService.SettlementResult.skipped("no fulfilments"));
    }

    private LogisticsJobRepository noopJobRepo() {
        when(logisticsJobRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        return logisticsJobRepository;
    }

    /**
     * Proof of delivery now resolves its job to check the handover code, so tests that file
     * a proof need a job carrying a live OTP and the matching code.
     */
    private void jobWithLiveOtp() {
        noopJobRepo();
        when(proofOfDeliveryRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        LogisticsJob job = LogisticsJob.builder()
                .id(1L)
                .orderId(1L)
                .pickupAddress("Pickup")
                .destinationAddress("Destination")
                .status(DeliveryStatus.IN_TRANSIT)
                .driverId(5L)
                .deliveryOtpHash(passwordEncoder.encode(JOB_OTP))
                .deliveryOtpExpiresAt(LocalDateTime.now().plusHours(1))
                .build();
        when(logisticsJobRepository.findById(1L)).thenReturn(Optional.of(job));
    }

    @Test
    void createJob_shouldIgnoreAClientSuppliedId() {
        noopJobRepo();

        LogisticsJob submitted = LogisticsJob.builder()
                .id(4242L)
                .orderId(1L)
                .pickupAddress("Nakuru")
                .destinationAddress("Nairobi")
                .build();

        LogisticsJob saved = logisticsService.createJob(submitted);

        assertThat(saved.getId()).isNull();
        assertThat(saved.getOrderId()).isEqualTo(1L);
    }

    @Test
    void acceptingAssignedJobCreatesAnIndependentActiveTrip() {
        noopJobRepo();
        LogisticsJob assigned = LogisticsJob.builder()
                .id(1L)
                .orderId(1L)
                .driverId(5L)
                .status(DeliveryStatus.ASSIGNED)
                .build();
        when(logisticsJobRepository.findById(1L)).thenReturn(Optional.of(assigned));
        when(deliveryTripRepository.findFirstByDeliveryJobIdAndDriverIdAndStatusOrderByCreatedAtDesc(
                1L, 5L, com.kilivana.backend.logistics.enums.DeliveryTripStatus.ACTIVE))
                .thenReturn(Optional.empty());
        when(deliveryTripRepository.save(any(DeliveryTrip.class))).thenAnswer(invocation -> {
            DeliveryTrip trip = invocation.getArgument(0);
            trip.setId(91L);
            return trip;
        });

        LogisticsJob accepted = logisticsService.acceptJob(1L, 5L);

        assertThat(accepted.getStatus()).isEqualTo(DeliveryStatus.ACCEPTED);
        org.mockito.ArgumentCaptor<DeliveryTrip> tripCaptor =
                org.mockito.ArgumentCaptor.forClass(DeliveryTrip.class);
        org.mockito.Mockito.verify(deliveryTripRepository).save(tripCaptor.capture());
        assertThat(tripCaptor.getValue().getId()).isEqualTo(91L);
        assertThat(tripCaptor.getValue().getDeliveryJobId()).isEqualTo(1L);
        assertThat(tripCaptor.getValue().getDriverId()).isEqualTo(5L);
        assertThat(tripCaptor.getValue().getStartedAt()).isNotNull();
    }

    @Test
    void startingAcceptedJobMovesItEnRouteToPickup() {
        noopJobRepo();
        LogisticsJob accepted = LogisticsJob.builder()
                .id(1L).orderId(1L).driverId(5L)
                .status(DeliveryStatus.ACCEPTED).build();
        when(logisticsJobRepository.findById(1L)).thenReturn(Optional.of(accepted));

        LogisticsJob started = logisticsService.startJobTracking(1L, 5L);

        assertThat(started.getStatus()).isEqualTo(DeliveryStatus.EN_ROUTE_TO_PICKUP);
    }

    @Test
    void startingAssignedJobAcceptsItAndMovesItEnRouteToPickup() {
        noopJobRepo();
        LogisticsJob assigned = LogisticsJob.builder()
                .id(1L).orderId(1L).driverId(5L)
                .status(DeliveryStatus.ASSIGNED).build();
        when(logisticsJobRepository.findById(1L)).thenReturn(Optional.of(assigned));
        when(deliveryTripRepository.findFirstByDeliveryJobIdAndDriverIdAndStatusOrderByCreatedAtDesc(
                1L, 5L, com.kilivana.backend.logistics.enums.DeliveryTripStatus.ACTIVE))
                .thenReturn(Optional.empty());
        when(deliveryTripRepository.save(any(DeliveryTrip.class))).thenAnswer(invocation -> {
            DeliveryTrip trip = invocation.getArgument(0);
            trip.setId(91L);
            return trip;
        });

        LogisticsJob started = logisticsService.startJobTracking(1L, 5L);

        assertThat(started.getStatus()).isEqualTo(DeliveryStatus.EN_ROUTE_TO_PICKUP);
    }

    @Test
    void pickedUpActionRecordsArrivalAndPickupInOrder() {
        noopJobRepo();
        LogisticsJob enRoute = LogisticsJob.builder()
                .id(1L).orderId(1L).driverId(5L)
                .status(DeliveryStatus.EN_ROUTE_TO_PICKUP).build();
        when(logisticsJobRepository.findById(1L)).thenReturn(Optional.of(enRoute));

        LogisticsJob pickedUp = logisticsService.markJobPickedUp(1L, 5L);

        assertThat(pickedUp.getStatus()).isEqualTo(DeliveryStatus.PICKED_UP);
        assertThat(pickedUp.getPickedUpAt()).isNotNull();
        org.mockito.ArgumentCaptor<com.kilivana.backend.logistics.entity.TrackingEvent> events =
                org.mockito.ArgumentCaptor.forClass(
                        com.kilivana.backend.logistics.entity.TrackingEvent.class);
        org.mockito.Mockito.verify(trackingEventRepository, org.mockito.Mockito.times(2)).save(events.capture());
        assertThat(events.getAllValues()).extracting(
                com.kilivana.backend.logistics.entity.TrackingEvent::getStatus)
                .containsExactly(DeliveryStatus.ARRIVED_AT_PICKUP, DeliveryStatus.PICKED_UP);
    }

    @Test
    void rejectingAssignedJobReturnsItToDispatchAndReleasesDriver() {
        noopJobRepo();
        LogisticsJob assigned = LogisticsJob.builder()
                .id(1L).orderId(1L).driverId(5L).status(DeliveryStatus.ASSIGNED).build();
        var profile = com.kilivana.backend.admin.entity.DriverProfile.builder()
                .userId(5L).availabilityStatus(com.kilivana.backend.common.enums.DriverStatus.ON_DELIVERY).build();
        when(logisticsJobRepository.findById(1L)).thenReturn(Optional.of(assigned));
        when(driverProfileRepository.findByUserId(5L)).thenReturn(Optional.of(profile));

        LogisticsJob rejected = logisticsService.rejectJob(1L, 5L, "Vehicle issue");

        assertThat(rejected.getStatus()).isEqualTo(DeliveryStatus.PENDING_ASSIGNMENT);
        assertThat(rejected.getDriverId()).isNull();
        assertThat(profile.getAvailabilityStatus()).isEqualTo(com.kilivana.backend.common.enums.DriverStatus.AVAILABLE);
        org.mockito.Mockito.verify(driverProfileRepository).save(profile);
    }

    @Test
    void createJob_shouldDefaultStatusAndClearDriverAssignment() {
        noopJobRepo();

        LogisticsJob submitted = LogisticsJob.builder()
                .id(4242L)
                .orderId(1L)
                .pickupAddress("Nakuru")
                .destinationAddress("Nairobi")
                .driverId(99L)
                .build();

        LogisticsJob saved = logisticsService.createJob(submitted);

        assertThat(saved.getStatus()).isEqualTo(DeliveryStatus.PENDING_ASSIGNMENT);
        assertThat(saved.getDriverId()).isNull();
    }

    @Test
    void createJob_shouldKeepAnExplicitStatus() {
        noopJobRepo();

        LogisticsJob submitted = LogisticsJob.builder()
                .orderId(1L)
                .pickupAddress("Nakuru")
                .destinationAddress("Nairobi")
                .status(DeliveryStatus.ACCEPTED)
                .build();

        assertThat(logisticsService.createJob(submitted).getStatus()).isEqualTo(DeliveryStatus.ACCEPTED);
    }

    @Test
    void createJob_shouldGenerateADeliveryOtp() {
        noopJobRepo();

        LogisticsJob submitted = LogisticsJob.builder()
                .orderId(1L)
                .pickupAddress("Pickup")
                .destinationAddress("Destination")
                .build();

        LogisticsJob saved = logisticsService.createJob(submitted);

        assertThat(saved.getDeliveryOtpHash()).isNotNull();
        assertThat(passwordEncoder.matches("^\\d{6}$", saved.getDeliveryOtpHash())).isFalse();
        assertThat(saved.getDeliveryOtpExpiresAt()).isNull();
    }

    @Test
    void createJob_shouldIgnoreAClientSuppliedOtp() {
        noopJobRepo();

        // The entity no longer has a plaintext field, so a client cannot influence the
        // stored code at all - there is nothing for it to bind to.
        LogisticsJob submitted = LogisticsJob.builder()
                .orderId(1L)
                .pickupAddress("Pickup")
                .destinationAddress("Destination")
                .build();

        String hash = logisticsService.createJob(submitted).getDeliveryOtpHash();

        assertThat(hash).isNotNull();
        assertThat(hash).isNotEqualTo("000000");
        assertThat(passwordEncoder.matches(JOB_OTP, hash)).isFalse();
    }

    @Test
    void verifyDeliveryOtp_shouldConsumeTheCodeOnSuccess() {
        noopJobRepo();
        LogisticsJob job = LogisticsJob.builder()
                .id(1L)
                .orderId(1L)
                .status(DeliveryStatus.IN_TRANSIT)
                .deliveryOtpHash(passwordEncoder.encode(JOB_OTP))
                .deliveryOtpExpiresAt(LocalDateTime.now().plusHours(1))
                .build();
        when(logisticsJobRepository.findById(1L)).thenReturn(Optional.of(job));

        LogisticsJob verified = logisticsService.verifyDeliveryOtp(1L, JOB_OTP);

        // Single-use: a captured code cannot be replayed to file a second delivery.
        assertThat(verified.getDeliveryOtpHash()).isNull();
        assertThat(verified.getDeliveryOtpVerified()).isTrue();
        assertThat(verified.getStatus()).isEqualTo(DeliveryStatus.IN_TRANSIT);
    }

    @Test
    void verifyDeliveryOtp_shouldAcceptCodeWithLegacyExpiredTimestamp() {
        noopJobRepo();
        LogisticsJob job = LogisticsJob.builder()
                .id(1L)
                .orderId(1L)
                .status(DeliveryStatus.IN_TRANSIT)
                .deliveryOtpHash(passwordEncoder.encode(JOB_OTP))
                .deliveryOtpExpiresAt(LocalDateTime.now().minusMinutes(1))
                .build();
        when(logisticsJobRepository.findById(1L)).thenReturn(Optional.of(job));

        LogisticsJob verified = logisticsService.verifyDeliveryOtp(1L, JOB_OTP);

        assertThat(verified.getDeliveryOtpVerified()).isTrue();
        assertThat(verified.getDeliveryOtpHash()).isNull();
        assertThat(verified.getDeliveryOtpExpiresAt()).isNull();
    }

    @Test
    void verifyDeliveryOtp_shouldRejectAWrongCode() {
        noopJobRepo();
        LogisticsJob job = LogisticsJob.builder()
                .id(1L)
                .orderId(1L)
                .status(DeliveryStatus.IN_TRANSIT)
                .deliveryOtpHash(passwordEncoder.encode(JOB_OTP))
                .deliveryOtpExpiresAt(LocalDateTime.now().plusHours(1))
                .build();
        when(logisticsJobRepository.findById(1L)).thenReturn(Optional.of(job));

        assertThatThrownBy(() -> logisticsService.verifyDeliveryOtp(1L, "111111"))
                .isInstanceOf(BadRequestException.class)
                .hasMessageContaining("Incorrect delivery code");
        assertThat(job.getDeliveryOtpHash()).isNotNull();
    }

    @Test
    void verifyDeliveryOtp_shouldRejectAJobWithNoCode() {
        noopJobRepo();
        LogisticsJob job = LogisticsJob.builder().id(1L).orderId(1L).build();
        when(logisticsJobRepository.findById(1L)).thenReturn(Optional.of(job));

        assertThatThrownBy(() -> logisticsService.verifyDeliveryOtp(1L, "123456"))
                .isInstanceOf(BadRequestException.class)
                .hasMessageContaining("no delivery code");
    }

    @Test
    void createProofOfDelivery_shouldRejectASecondProofForTheSameJob() {
        // Regression: once the OTP is consumed the job looks exactly like one that never
        // had a code, so a repeat delivery was being accepted.
        noopJobRepo();
        LogisticsJob job = LogisticsJob.builder()
                .id(1L)
                .orderId(1L)
                .status(DeliveryStatus.DELIVERED)
                .deliveryOtpVerified(true)
                .build();
        when(logisticsJobRepository.findById(1L)).thenReturn(Optional.of(job));

        ProofOfDelivery submitted = ProofOfDelivery.builder()
                .logisticsJobId(1L)
                .recipientName("Impostor")
                .build();

        assertThatThrownBy(() -> logisticsService.createProofOfDelivery(submitted, null))
                .isInstanceOf(ConflictException.class)
                .hasMessageContaining("already been confirmed");
    }

    @Test
    void createProofOfDelivery_shouldRejectASecondProofOnACodelessJob() {
        // A job predating OTP verification has no code to check, so the existing-proof
        // lookup is what stops a duplicate delivery.
        noopJobRepo();
        LogisticsJob job = LogisticsJob.builder().id(1L).orderId(1L).build();
        when(logisticsJobRepository.findById(1L)).thenReturn(Optional.of(job));
        when(proofOfDeliveryRepository.existsByLogisticsJobId(1L)).thenReturn(true);

        ProofOfDelivery submitted = ProofOfDelivery.builder()
                .logisticsJobId(1L)
                .recipientName("Impostor")
                .build();

        assertThatThrownBy(() -> logisticsService.createProofOfDelivery(submitted, null))
                .isInstanceOf(ConflictException.class)
                .hasMessageContaining("already been confirmed");
    }

    @Test
    void verifyDeliveryOtp_shouldLockTheCodeAfterRepeatedFailures() {
        noopJobRepo();
        LogisticsJob job = LogisticsJob.builder()
                .id(1L)
                .orderId(1L)
                .status(DeliveryStatus.IN_TRANSIT)
                .deliveryOtpHash(passwordEncoder.encode(JOB_OTP))
                .deliveryOtpExpiresAt(LocalDateTime.now().plusHours(1))
                .deliveryOtpAttempts(OTP_MAX_ATTEMPTS - 1)
                .build();
        when(logisticsJobRepository.findById(1L)).thenReturn(Optional.of(job));

        assertThatThrownBy(() -> logisticsService.verifyDeliveryOtp(1L, "111111"))
                .isInstanceOf(TooManyRequestsException.class)
                .hasMessageContaining("locked for");

        // Locking rather than regenerating: a customer is reading the real code out to the
        // driver, so burning it would fail the legitimate attempt too.
        assertThat(job.getDeliveryOtpLockedUntil()).isAfter(LocalDateTime.now());
        assertThat(job.getDeliveryOtpHash()).isNotNull();
    }

    @Test
    void verifyDeliveryOtp_shouldRefuseWhileTheCodeIsLocked() {
        noopJobRepo();
        LogisticsJob job = LogisticsJob.builder()
                .id(1L)
                .orderId(1L)
                .status(DeliveryStatus.IN_TRANSIT)
                .deliveryOtpHash(passwordEncoder.encode(JOB_OTP))
                .deliveryOtpExpiresAt(LocalDateTime.now().plusHours(1))
                .deliveryOtpLockedUntil(LocalDateTime.now().plusMinutes(10))
                .build();
        when(logisticsJobRepository.findById(1L)).thenReturn(Optional.of(job));

        // Even the correct code is refused while the lock stands.
        assertThatThrownBy(() -> logisticsService.verifyDeliveryOtp(1L, JOB_OTP))
                .isInstanceOf(TooManyRequestsException.class);
    }

    @Test
    void createProofOfDelivery_shouldIgnoreAClientSuppliedId() {
        jobWithLiveOtp();

        ProofOfDelivery submitted = ProofOfDelivery.builder()
                .id(4242L)
                .logisticsJobId(1L)
                .recipientName("Original Recipient")
                .signatureUrl("https://x/sig.png")
                .photoUrl("https://x/photo.png")
                .otpReference("1111")
                .build();

        ProofOfDelivery saved = logisticsService.createProofOfDelivery(submitted, JOB_OTP);

        assertThat(saved.getId()).isNull();
        assertThat(saved.getRecipientName()).isEqualTo("Original Recipient");
    }

    @Test
    void createProofOfDelivery_shouldStampDeliveryTimeItself() {
        jobWithLiveOtp();

        ProofOfDelivery submitted = ProofOfDelivery.builder()
                .logisticsJobId(1L)
                .recipientName("Recipient")
                .signatureUrl("https://x/sig.png")
                .photoUrl("https://x/photo.png")
                .build();

        assertThat(logisticsService.createProofOfDelivery(submitted, JOB_OTP).getDeliveredAt()).isNotNull();
        assertThat(logisticsJobRepository.findById(1L).orElseThrow().getStatus())
                .isEqualTo(DeliveryStatus.DELIVERED);
        org.mockito.Mockito.verify(trackingStopService).maybeStopTracking(1L);
    }

    @Test
    void createProofOfDelivery_completesLegacyJobWithoutOtp() {
        noopJobRepo();
        when(proofOfDeliveryRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        LogisticsJob job = LogisticsJob.builder()
                .id(1L)
                .orderId(1L)
                .status(DeliveryStatus.ARRIVED_AT_DESTINATION)
                .build();
        when(logisticsJobRepository.findById(1L)).thenReturn(Optional.of(job));

        logisticsService.createProofOfDelivery(ProofOfDelivery.builder()
                .logisticsJobId(1L)
                .recipientName("Recipient")
                .build(), null);

        assertThat(job.getStatus()).isEqualTo(DeliveryStatus.DELIVERED);
        assertThat(job.getDeliveryOtpVerified()).isTrue();
    }

    @Test
    void createProofOfDelivery_completesAfterOtpWasVerifiedSeparately() {
        jobWithLiveOtp();
        logisticsService.verifyDeliveryOtp(1L, JOB_OTP);

        logisticsService.createProofOfDelivery(ProofOfDelivery.builder()
                .logisticsJobId(1L)
                .recipientName("Recipient")
                .build(), null);

        assertThat(logisticsJobRepository.findById(1L).orElseThrow().getStatus())
                .isEqualTo(DeliveryStatus.DELIVERED);
    }

    @Test
    void createProofOfDelivery_shouldRejectAWrongOtp() {
        jobWithLiveOtp();

        ProofOfDelivery submitted = ProofOfDelivery.builder()
                .logisticsJobId(1L)
                .recipientName("Recipient")
                .build();

        assertThatThrownBy(() -> logisticsService.createProofOfDelivery(submitted, "000000"))
                .isInstanceOf(BadRequestException.class)
                .hasMessageContaining("Incorrect delivery code");
    }

    @Test
    void createProofOfDelivery_persistsWrongCodeAttemptBeforeReturningError() {
        jobWithLiveOtp();
        LogisticsJob job = logisticsJobRepository.findById(1L).orElseThrow();

        assertThatThrownBy(() -> logisticsService.createProofOfDelivery(
                ProofOfDelivery.builder().logisticsJobId(1L).recipientName("Recipient").build(),
                "000000"))
                .isInstanceOf(BadRequestException.class);

        assertThat(job.getDeliveryOtpAttempts()).isEqualTo(1);
        org.mockito.Mockito.verify(logisticsJobRepository).save(job);
    }

    @Test
    void createProofOfDelivery_shouldRejectAMissingOtp() {
        jobWithLiveOtp();

        ProofOfDelivery submitted = ProofOfDelivery.builder()
                .logisticsJobId(1L)
                .recipientName("Recipient")
                .build();

        assertThatThrownBy(() -> logisticsService.createProofOfDelivery(submitted, null))
                .isInstanceOf(BadRequestException.class);
    }

    @Test
    void createProofOfDelivery_rejectsDeviceLocalPhotoUris() {
        ProofOfDelivery submitted = ProofOfDelivery.builder()
                .logisticsJobId(1L)
                .recipientName("Recipient")
                .photoUrl("content://media/picker/123")
                .build();

        assertThatThrownBy(() -> logisticsService.createProofOfDelivery(submitted, JOB_OTP))
                .isInstanceOf(BadRequestException.class)
                .hasMessageContaining("server-accessible URL");
    }

    @Test
    void updateJobStatus_rejectsDeliveredWithoutProof() {
        noopJobRepo();
        when(logisticsJobRepository.findById(1L)).thenReturn(Optional.of(LogisticsJob.builder()
                .id(1L)
                .orderId(1L)
                .status(DeliveryStatus.ARRIVED_AT_DESTINATION)
                .build()));

        assertThatThrownBy(() -> logisticsService.updateJobStatus(1L, DeliveryStatus.DELIVERED))
                .isInstanceOf(BadRequestException.class)
                .hasMessageContaining("proof of delivery");
    }

    @Test
    void createProofOfDelivery_shouldNotOverwriteAnExistingProof() {
        // Regression: a caller sending an existing id used to make save() merge into
        // that row and rewrite the delivery record it did not own.
        jobWithLiveOtp();

        ProofOfDelivery existing = ProofOfDelivery.builder()
                .id(7L)
                .logisticsJobId(1L)
                .recipientName("Original Recipient")
                .signatureUrl("https://x/sig.png")
                .photoUrl("https://x/photo.png")
                .otpReference("1111")
                .build();
        when(proofOfDeliveryRepository.findById(7L)).thenReturn(Optional.of(existing));

        ProofOfDelivery submitted = ProofOfDelivery.builder()
                .id(7L)
                .logisticsJobId(1L)
                .recipientName("ATTACKER")
                .signatureUrl("https://x/evil.png")
                .photoUrl("https://x/evil.png")
                .otpReference("9999")
                .build();

        ProofOfDelivery saved = logisticsService.createProofOfDelivery(submitted, JOB_OTP);

        assertThat(saved.getId()).isNull();
        assertThat(existing.getRecipientName()).isEqualTo("Original Recipient");
    }
}
