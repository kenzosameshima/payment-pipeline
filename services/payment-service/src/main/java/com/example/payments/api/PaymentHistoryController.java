package com.example.payments.api;

import com.example.payments.repository.PaymentRepository;
import com.example.payments.repository.PaymentStatusChanges;
import com.example.payments.service.exception.PaymentNotFoundException;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/** What a payment went through, for operators. */
@RestController
public class PaymentHistoryController {

    private final PaymentRepository payments;
    private final PaymentStatusChanges statusChanges;

    public PaymentHistoryController(PaymentRepository payments, PaymentStatusChanges statusChanges) {
        this.payments = payments;
        this.statusChanges = statusChanges;
    }

    /** Every status the payment has had and what changed it, oldest first. */
    @GetMapping("/api/v1/payments/{paymentId}/history")
    public List<PaymentStatusChanges.Change> history(@PathVariable UUID paymentId) {
        if (!payments.existsById(paymentId)) {
            throw new PaymentNotFoundException(paymentId);
        }
        return statusChanges.of(paymentId);
    }
}
