package com.dezxxx.payment.mapper;

import com.dezxxx.payment.api.model.PaymentDto;
import com.dezxxx.payment.api.model.PaymentMethodDto;
import com.dezxxx.payment.api.model.PaymentStatusDto;
import com.dezxxx.payment.api.model.PaymentTypeDto;
import com.dezxxx.payment.entity.Payment;
import com.dezxxx.payment.entity.PaymentMethodRule;
import com.dezxxx.payment.entity.PaymentType;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import org.springframework.stereotype.Component;

@Component
public class PaymentMapper {

    // the limits come from the rule that applies, the rest from its method
    public PaymentMethodDto toPaymentMethodDto(PaymentMethodRule rule) {
        return new PaymentMethodDto()
                .uid(rule.getPaymentMethod().getUid())
                .code(rule.getPaymentMethod().getCode())
                .name(rule.getPaymentMethod().getName())
                .currencyCode(rule.getCurrencyCode())
                .minAmount(rule.getMinAmount())
                .maxAmount(rule.getMaxAmount());
    }

    public PaymentDto toPaymentDto(Payment payment) {
        return new PaymentDto()
                .paymentId(payment.getPaymentId())
                .paymentKey(payment.getPaymentKey())
                .type(PaymentTypeDto.valueOf(payment.getType().name()))
                .status(PaymentStatusDto.valueOf(payment.getStatus().name()))
                .amount(payment.getAmount())
                .currencyCode(payment.getCurrencyCode())
                .paymentMethodId(payment.getPaymentMethodUid())
                .providerPaymentId(payment.getProviderPaymentId())
                .failureReason(payment.getFailureReason())
                .createdAt(utc(payment.getCreatedAt()))
                .updatedAt(utc(payment.getUpdatedAt()));
    }

    public PaymentType toPaymentType(PaymentTypeDto type) {
        return PaymentType.valueOf(type.name());
    }

    private static OffsetDateTime utc(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC);
    }
}
