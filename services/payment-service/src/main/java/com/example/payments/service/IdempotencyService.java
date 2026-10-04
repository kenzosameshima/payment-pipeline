package com.example.payments.service;

import com.example.messaging.MessagingTime;
import com.example.payments.domain.IdempotencyOperation;
import com.example.payments.domain.IdempotencyRecord;
import com.example.payments.domain.IdempotencyRecordStatus;
import com.example.payments.domain.Payment;
import com.example.payments.repository.IdempotencyRecordRepository;
import com.example.payments.repository.PaymentRepository;
import com.example.payments.service.exception.IdempotencyConflictException;
import com.example.payments.service.exception.IdempotencyRequestInProgressException;
import com.example.payments.service.exception.PaymentNotFoundException;
import jakarta.transaction.Transactional;
import org.springframework.stereotype.Service;

import java.time.OffsetDateTime;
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

    @Transactional
    public Payment execute(IdempotencyOperation operation,
                           String idempotencyKey,
                           Supplier<Payment> operationHandler) {
        boolean claimed = idempotencyRecordRepository.claimKey(operation, idempotencyKey, MessagingTime.now()) == 1;
        IdempotencyRecord record = idempotencyRecordRepository
                .findByOperationAndIdempotencyKey(operation, idempotencyKey)
                .orElseThrow(() -> new IdempotencyConflictException(operation.name(), idempotencyKey));

        if (!claimed) {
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

    private void completeRecord(IdempotencyRecord record, UUID paymentId) {
        record.setStatus(IdempotencyRecordStatus.COMPLETED);
        record.setPaymentId(paymentId);
        record.setUpdatedAt(MessagingTime.now());
        idempotencyRecordRepository.saveAndFlush(record);
    }
}
