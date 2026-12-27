package com.example.payments.service;

import com.example.messaging.MessagingTime;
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
import jakarta.transaction.Transactional;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.UUID;
import java.util.function.Supplier;

@Service
public class IdempotencyService {

    private final IdempotencyRecordRepository idempotencyRecordRepository;
    private final PaymentRepository paymentRepository;
    private final PaymentMetrics metrics;

    public IdempotencyService(IdempotencyRecordRepository idempotencyRecordRepository,
                              PaymentRepository paymentRepository,
                              PaymentMetrics metrics) {
        this.idempotencyRecordRepository = idempotencyRecordRepository;
        this.paymentRepository = paymentRepository;
        this.metrics = metrics;
    }

    /**
     * Runs the operation once per (caller, operation, key) and replays its result for a retry.
     *
     * @param caller  the subject whose key it is: the same key from another caller is another key
     * @param request what the operation is asked to do, in a canonical form (see {@link PaymentService}): a
     *                retry has the same one, so a key that comes back with a different one is a client mistake
     *                and is refused rather than answered with the result of the first request
     */
    @Transactional
    public Payment execute(String caller,
                           IdempotencyOperation operation,
                           String idempotencyKey,
                           String request,
                           Supplier<Payment> operationHandler) {
        if (idempotencyRecordRepository.existsByOperationAndIdempotencyKeyAndCallerIsNull(operation, idempotencyKey)) {
            // Used before keys belonged to a caller. This may be a late retry or somebody else, and nothing can tell which.
            throw new IdempotencyKeyReusedException(operation.name(), idempotencyKey);
        }

        String fingerprint = fingerprint(request);
        boolean claimed = idempotencyRecordRepository.claimKey(caller, operation, idempotencyKey, fingerprint, MessagingTime.now()) == 1;
        IdempotencyRecord record = idempotencyRecordRepository
                .findByCallerAndOperationAndIdempotencyKey(caller, operation, idempotencyKey)
                .orElseThrow(() -> new IdempotencyConflictException(operation.name(), idempotencyKey));

        if (!claimed) {
            if (!fingerprint.equals(record.getRequestFingerprint())) {
                throw new IdempotencyKeyReusedException(operation.name(), idempotencyKey);
            }
            return replayExisting(record, operation, idempotencyKey);
        }

        // If the handler throws, the transaction rolls back and takes the PROCESSING marker with it,
        // so the client can retry with the same key.
        Payment payment = operationHandler.get();
        completeRecord(record, payment.getId());
        metrics.operationExecuted(operation);
        return payment;
    }

    private Payment replayExisting(IdempotencyRecord existing,
                                   IdempotencyOperation operation,
                                   String idempotencyKey) {
        if (existing.getStatus() == IdempotencyRecordStatus.PROCESSING) {
            metrics.operationInProgress(operation);
            throw new IdempotencyRequestInProgressException(operation.name(), idempotencyKey);
        }

        UUID paymentId = existing.getPaymentId();
        if (paymentId == null) {
            throw new IdempotencyConflictException(operation.name(), idempotencyKey);
        }

        Payment payment = paymentRepository.findById(paymentId)
                .orElseThrow(() -> new PaymentNotFoundException(paymentId));
        metrics.operationReplayed(operation);
        return payment;
    }

    private static String fingerprint(String request) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(request.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException ex) {
            // Every Java platform has SHA-256.
            throw new IllegalStateException("SHA-256 is not available", ex);
        }
    }

    private void completeRecord(IdempotencyRecord record, UUID paymentId) {
        record.setStatus(IdempotencyRecordStatus.COMPLETED);
        record.setPaymentId(paymentId);
        record.setUpdatedAt(MessagingTime.now());
        idempotencyRecordRepository.saveAndFlush(record);
    }
}
