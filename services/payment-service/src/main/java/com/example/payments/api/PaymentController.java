package com.example.payments.api;

import com.example.httpsecurity.Caller;
import com.example.payments.api.dto.AuthorizePaymentRequest;
import com.example.payments.api.dto.CreatePaymentRequest;
import com.example.payments.api.dto.PaymentResponse;
import com.example.payments.api.dto.RefundPaymentRequest;
import com.example.payments.api.dto.SettlePaymentRequest;
import com.example.payments.domain.PaymentStatus;
import com.example.payments.service.PaymentService;
import com.example.payments.service.exception.MissingIdempotencyKeyException;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

@RestController
@RequestMapping("/api/v1/payments")
public class PaymentController {

    private final PaymentService paymentService;

    public PaymentController(PaymentService paymentService) {
        this.paymentService = paymentService;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public PaymentResponse createPayment(Caller caller,
                                         @Valid @RequestBody CreatePaymentRequest request,
                                         @RequestHeader("Idempotency-Key") String idempotencyKey) {
        return paymentService.createPayment(caller, request, requireIdempotencyKey(idempotencyKey));
    }

    @PostMapping("/{paymentId}/authorize")
    public ResponseEntity<PaymentResponse> authorizePayment(Caller caller,
                                                            @PathVariable UUID paymentId,
                                                            @Valid @RequestBody AuthorizePaymentRequest request,
                                                            @RequestHeader("Idempotency-Key") String idempotencyKey) {
        return answered(paymentService.authorizePayment(caller, paymentId, request, requireIdempotencyKey(idempotencyKey)), PaymentStatus.CREATED);
    }

    @PostMapping("/{paymentId}/settle")
    public ResponseEntity<PaymentResponse> settlePayment(Caller caller,
                                                         @PathVariable UUID paymentId,
                                                         @Valid @RequestBody SettlePaymentRequest request,
                                                         @RequestHeader("Idempotency-Key") String idempotencyKey) {
        return answered(paymentService.settlePayment(caller, paymentId, request, requireIdempotencyKey(idempotencyKey)), PaymentStatus.AUTHORIZED);
    }

    @PostMapping("/{paymentId}/refund")
    public ResponseEntity<PaymentResponse> refundPayment(Caller caller,
                                                         @PathVariable UUID paymentId,
                                                         @Valid @RequestBody RefundPaymentRequest request,
                                                         @RequestHeader("Idempotency-Key") String idempotencyKey) {
        return answered(paymentService.refundPayment(caller, paymentId, request, requireIdempotencyKey(idempotencyKey)), PaymentStatus.SETTLED);
    }

    /** 202 if the payment has not left the state it was in: the provider has not answered yet, and a retry will tell. */
    private static ResponseEntity<PaymentResponse> answered(PaymentResponse payment, PaymentStatus before) {
        return ResponseEntity.status(payment.getStatus() == before ? HttpStatus.ACCEPTED : HttpStatus.OK).body(payment);
    }

    private String requireIdempotencyKey(String idempotencyKey) {
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            throw new MissingIdempotencyKeyException();
        }
        return idempotencyKey;
    }
}
