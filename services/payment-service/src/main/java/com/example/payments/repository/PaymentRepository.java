package com.example.payments.repository;

import com.example.payments.domain.Payment;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;
import java.util.UUID;

public interface PaymentRepository extends JpaRepository<Payment, UUID> {

    /** The first payment made for a merchant reference (an order id, for payments made by command). */
    Optional<Payment> findFirstByMerchantReferenceOrderByCreatedAtAsc(String merchantReference);
}
