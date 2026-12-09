package com.dezxxx.payment.service;

import com.dezxxx.payment.api.model.PaymentDto;

// created: this request wrote the row (201); false: the payment existed before (200)
public record PaymentCreationResult(PaymentDto payment, boolean created) {
}
