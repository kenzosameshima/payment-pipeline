package com.example.payments.service;

import com.example.payments.domain.IdempotencyOperation;
import com.example.payments.domain.IdempotencyRecord;
import com.example.payments.domain.IdempotencyRecordStatus;
import com.example.payments.domain.Payment;
import com.example.payments.repository.IdempotencyRecordRepository;
import com.example.payments.repository.PaymentRepository;
import com.example.payments.service.exception.IdempotencyConflictException;
import com.example.payments.service.exception.IdempotencyKeyReusedException;
import com.example.payments.service.exception.IdempotencyRequestInProgressException;
import com.example.payments.service.exception.PaymentNotFoundException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.mockito.junit.jupiter.MockitoExtension;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.OffsetDateTime;
import java.util.HexFormat;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class IdempotencyServiceTest {

    @Mock
    private IdempotencyRecordRepository idempotencyRecordRepository;

    @Mock
    private PaymentRepository paymentRepository;

    private SimpleMeterRegistry meters;

    private IdempotencyService idempotencyService;

    @BeforeEach
    void setUp() {
        meters = new SimpleMeterRegistry();
        idempotencyService = new IdempotencyService(idempotencyRecordRepository, paymentRepository, new PaymentMetrics(meters));
    }

    @Test
    void shouldReturnExistingPaymentForIdempotentReplay() {
        UUID paymentId = UUID.randomUUID();
        IdempotencyRecord record = record(IdempotencyOperation.CREATE_PAYMENT, "idem-1",
                IdempotencyRecordStatus.COMPLETED, paymentId);
        Payment existingPayment = new Payment();
        existingPayment.setId(paymentId);

        keyAlreadyClaimed(IdempotencyOperation.CREATE_PAYMENT, "idem-1", record);
        when(paymentRepository.findById(paymentId)).thenReturn(Optional.of(existingPayment));
        AtomicBoolean handlerRan = new AtomicBoolean(false);

        Payment result = idempotencyService.execute("alice", IdempotencyOperation.CREATE_PAYMENT, "idem-1", "request", () -> {
            handlerRan.set(true);
            return new Payment();
        });

        assertEquals(paymentId, result.getId());
        assertFalse(handlerRan.get(), "a replay must not re-run the business logic");
        assertEquals(1.0, outcomeCount("CREATE_PAYMENT", "replayed"));
        assertEquals(0.0, outcomeCount("CREATE_PAYMENT", "executed"));
    }

    @Test
    void shouldRefuseAKeyThatWasUsedForADifferentRequestWithoutRunningTheOperation() {
        IdempotencyRecord record = record(IdempotencyOperation.CREATE_PAYMENT, "idem-1",
                IdempotencyRecordStatus.COMPLETED, UUID.randomUUID());
        record.setRequestFingerprint(sha256("the first request"));
        keyAlreadyClaimed(IdempotencyOperation.CREATE_PAYMENT, "idem-1", record);
        AtomicBoolean handlerRan = new AtomicBoolean(false);

        assertThrows(IdempotencyKeyReusedException.class,
                () -> idempotencyService.execute("alice", IdempotencyOperation.CREATE_PAYMENT, "idem-1", "another request", () -> {
                    handlerRan.set(true);
                    return new Payment();
                }));

        assertFalse(handlerRan.get());
        assertEquals(0.0, outcomeCount("CREATE_PAYMENT", "replayed"), "a refused request is not a replay");
    }

    @Test
    void shouldReplayWhenTheRetryIsTheSameRequest() {
        UUID paymentId = UUID.randomUUID();
        IdempotencyRecord record = record(IdempotencyOperation.CREATE_PAYMENT, "idem-1",
                IdempotencyRecordStatus.COMPLETED, paymentId);
        record.setRequestFingerprint(sha256("the request"));
        Payment existingPayment = new Payment();
        existingPayment.setId(paymentId);
        keyAlreadyClaimed(IdempotencyOperation.CREATE_PAYMENT, "idem-1", record);
        when(paymentRepository.findById(paymentId)).thenReturn(Optional.of(existingPayment));

        Payment result = idempotencyService.execute("alice", IdempotencyOperation.CREATE_PAYMENT, "idem-1", "the request", Payment::new);

        assertEquals(paymentId, result.getId());
    }

    @Test
    void shouldStoreTheFingerprintOfTheRequestWhenClaimingTheKey() {
        Payment payment = new Payment();
        payment.setId(UUID.randomUUID());
        IdempotencyRecord marker = record(IdempotencyOperation.CREATE_PAYMENT, "idem-new",
                IdempotencyRecordStatus.PROCESSING, null);
        when(idempotencyRecordRepository.claimKey(eq("alice"), eq(IdempotencyOperation.CREATE_PAYMENT), eq("idem-new"), eq(sha256("the request")), any(OffsetDateTime.class)))
                .thenReturn(1);
        when(idempotencyRecordRepository.findByCallerAndOperationAndIdempotencyKey("alice", IdempotencyOperation.CREATE_PAYMENT, "idem-new"))
                .thenReturn(Optional.of(marker));

        idempotencyService.execute("alice", IdempotencyOperation.CREATE_PAYMENT, "idem-new", "the request", () -> payment);

        verify(idempotencyRecordRepository).claimKey(eq("alice"), eq(IdempotencyOperation.CREATE_PAYMENT), eq("idem-new"), eq(sha256("the request")), any(OffsetDateTime.class));
    }

    @Test
    void shouldRejectReplayWhenRecordHasNoPaymentId() {
        IdempotencyRecord record = record(IdempotencyOperation.CREATE_PAYMENT, "idem-1",
                IdempotencyRecordStatus.COMPLETED, null);
        keyAlreadyClaimed(IdempotencyOperation.CREATE_PAYMENT, "idem-1", record);

        assertThrows(IdempotencyConflictException.class,
                () -> idempotencyService.execute("alice", IdempotencyOperation.CREATE_PAYMENT, "idem-1", "request", Payment::new));
    }

    @Test
    void shouldThrowWhenReplayPaymentNotFound() {
        UUID paymentId = UUID.randomUUID();
        IdempotencyRecord record = record(IdempotencyOperation.AUTHORIZE_PAYMENT, "idem-auth",
                IdempotencyRecordStatus.COMPLETED, paymentId);
        keyAlreadyClaimed(IdempotencyOperation.AUTHORIZE_PAYMENT, "idem-auth", record);
        when(paymentRepository.findById(paymentId)).thenReturn(Optional.empty());

        assertThrows(PaymentNotFoundException.class,
                () -> idempotencyService.execute("alice", IdempotencyOperation.AUTHORIZE_PAYMENT, "idem-auth", "request", Payment::new));
    }

    @Test
    void shouldCompleteTheClaimedRecordForAFreshRequest() {
        UUID paymentId = UUID.randomUUID();
        Payment payment = new Payment();
        payment.setId(paymentId);
        IdempotencyRecord marker = record(IdempotencyOperation.SETTLE_PAYMENT, "idem-settle",
                IdempotencyRecordStatus.PROCESSING, null);

        when(idempotencyRecordRepository.claimKey(eq("alice"), eq(IdempotencyOperation.SETTLE_PAYMENT), eq("idem-settle"), any(String.class), any(OffsetDateTime.class)))
                .thenReturn(1);
        when(idempotencyRecordRepository.findByCallerAndOperationAndIdempotencyKey("alice", IdempotencyOperation.SETTLE_PAYMENT, "idem-settle"))
                .thenReturn(Optional.of(marker));

        Payment result = idempotencyService.execute("alice", IdempotencyOperation.SETTLE_PAYMENT, "idem-settle", "request", () -> payment);

        assertEquals(paymentId, result.getId());
        verify(idempotencyRecordRepository).saveAndFlush(marker);
        assertEquals(IdempotencyRecordStatus.COMPLETED, marker.getStatus());
        assertEquals(paymentId, marker.getPaymentId());
        assertEquals(1.0, outcomeCount("SETTLE_PAYMENT", "executed"));
    }

    @Test
    void shouldReturnConflictWhenRecordIsStillProcessing() {
        IdempotencyRecord existing = record(IdempotencyOperation.CREATE_PAYMENT, "idem-c",
                IdempotencyRecordStatus.PROCESSING, null);
        keyAlreadyClaimed(IdempotencyOperation.CREATE_PAYMENT, "idem-c", existing);

        assertThrows(IdempotencyRequestInProgressException.class,
                () -> idempotencyService.execute("alice", IdempotencyOperation.CREATE_PAYMENT, "idem-c", "request", Payment::new));
        assertEquals(1.0, outcomeCount("CREATE_PAYMENT", "in_progress"));
    }

    @Test
    void shouldFailWhenKeyIsClaimedByOthersButTheRecordCannotBeRead() {
        when(idempotencyRecordRepository.claimKey(eq("alice"), eq(IdempotencyOperation.CREATE_PAYMENT), eq("idem-gone"), any(String.class), any(OffsetDateTime.class)))
                .thenReturn(0);
        when(idempotencyRecordRepository.findByCallerAndOperationAndIdempotencyKey("alice", IdempotencyOperation.CREATE_PAYMENT, "idem-gone"))
                .thenReturn(Optional.empty());

        assertThrows(IdempotencyConflictException.class,
                () -> idempotencyService.execute("alice", IdempotencyOperation.CREATE_PAYMENT, "idem-gone", "request", Payment::new));
    }

    @Test
    void shouldPropagateBusinessFailureWithoutCompletingTheRecord() {
        IdempotencyRecord marker = record(IdempotencyOperation.CREATE_PAYMENT, "idem-fail",
                IdempotencyRecordStatus.PROCESSING, null);
        when(idempotencyRecordRepository.claimKey(eq("alice"), eq(IdempotencyOperation.CREATE_PAYMENT), eq("idem-fail"), any(String.class), any(OffsetDateTime.class)))
                .thenReturn(1);
        when(idempotencyRecordRepository.findByCallerAndOperationAndIdempotencyKey("alice", IdempotencyOperation.CREATE_PAYMENT, "idem-fail"))
                .thenReturn(Optional.of(marker));

        assertThrows(IllegalStateException.class,
                () -> idempotencyService.execute("alice", IdempotencyOperation.CREATE_PAYMENT, "idem-fail", "request", () -> {
                    throw new IllegalStateException("boom");
                }));

        // The surrounding transaction rolls back the marker; the service must not mark it completed.
        verify(idempotencyRecordRepository, never()).saveAndFlush(any(IdempotencyRecord.class));
        assertEquals(IdempotencyRecordStatus.PROCESSING, marker.getStatus());
        assertEquals(0.0, outcomeCount("CREATE_PAYMENT", "executed"), "a failed operation is not counted as executed");
    }

    @Test
    void shouldRefuseAKeyThatWasRecordedWithoutACallerBeforeClaimingAnything() {
        when(idempotencyRecordRepository.existsByOperationAndIdempotencyKeyAndCallerIsNull(IdempotencyOperation.CREATE_PAYMENT, "idem-old"))
                .thenReturn(true);

        assertThrows(IdempotencyKeyReusedException.class,
                () -> idempotencyService.execute("alice", IdempotencyOperation.CREATE_PAYMENT, "idem-old", "request", Payment::new));

        verify(idempotencyRecordRepository, never()).claimKey(any(), any(), any(), any(), any());
    }

    private static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private double outcomeCount(String operation, String outcome) {
        return meters.counter("payments.idempotency", "operation", operation, "outcome", outcome).count();
    }

    private void keyAlreadyClaimed(IdempotencyOperation operation, String key, IdempotencyRecord record) {
        when(idempotencyRecordRepository.claimKey(eq("alice"), eq(operation), eq(key), any(String.class), any(OffsetDateTime.class))).thenReturn(0);
        when(idempotencyRecordRepository.findByCallerAndOperationAndIdempotencyKey("alice", operation, key)).thenReturn(Optional.of(record));
    }

    private IdempotencyRecord record(IdempotencyOperation operation, String key,
                                     IdempotencyRecordStatus status, UUID paymentId) {
        IdempotencyRecord record = new IdempotencyRecord();
        record.setOperation(operation);
        record.setIdempotencyKey(key);
        record.setRequestFingerprint(sha256("request"));
        record.setStatus(status);
        record.setPaymentId(paymentId);
        record.setCreatedAt(OffsetDateTime.now());
        return record;
    }
}
