package com.dezxxx.payment.service;

import com.dezxxx.event.PaymentOutcome;
import com.dezxxx.event.PaymentStatusUpdated;
import com.dezxxx.payment.api.model.CreatePaymentRequestDto;
import com.dezxxx.payment.api.model.PaymentDto;
import com.dezxxx.payment.api.model.PaymentMethodDto;
import com.dezxxx.payment.entity.Payment;
import com.dezxxx.payment.entity.PaymentMethodRule;
import com.dezxxx.payment.entity.PaymentStatus;
import com.dezxxx.payment.entity.PaymentType;
import com.dezxxx.payment.exception.ErrorCode;
import com.dezxxx.payment.exception.PaymentServiceException;
import com.dezxxx.payment.mapper.PaymentMapper;
import com.dezxxx.payment.metrics.PaymentMetrics;
import com.dezxxx.payment.provider.PaymentProviderPort;
import com.dezxxx.payment.provider.ProviderPaymentRequest;
import com.dezxxx.payment.provider.ProviderResult;
import com.dezxxx.payment.repository.PaymentMethodRepository;
import com.dezxxx.payment.repository.PaymentRepository;
import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.spi.LoggingEventBuilder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Slf4j
@Service
@RequiredArgsConstructor
public class PaymentService {

    // failure_reason is VARCHAR(64): a longer reason from the event would fail the UPDATE
    private static final int FAILURE_REASON_MAX_LENGTH = 64;

    private static final String NO_REASON = "NO_REASON";

    private static final String PAYMENT_KEY = "payment_key";
    private static final String PAYMENT_ID = "payment_id";
    private static final String TYPE = "type";
    private static final String STATUS = "status";

    private final PaymentRepository paymentRepository;
    private final PaymentMethodRepository paymentMethodRepository;
    private final PaymentProviderPort paymentProviderPort;
    private final PaymentMapper paymentMapper;
    private final PaymentMetrics metrics;

    public List<PaymentMethodDto> findPaymentMethods(String currencyCode, String countryAlpha3) {
        return applicableRules(currencyCode, countryAlpha3).stream()
                .map(paymentMapper::toPaymentMethodDto)
                .toList();
    }

    public PaymentDto findPayment(UUID paymentKey) {
        return paymentMapper.toPaymentDto(paymentOf(paymentKey));
    }

    // the key first: a repeat gets its stored payment, the method rules apply only to a new payment.
    // No DB transaction around the provider call: the NEW row is committed before it, the result after it
    public PaymentCreationResult create(CreatePaymentRequestDto request) {
        UUID paymentKey = request.getPaymentKey();
        Optional<Payment> existing = paymentRepository.findByPaymentKey(paymentKey);
        if (existing.isPresent()) {
            return repeat(existing.get(), request);
        }
        PaymentType type = paymentMapper.toPaymentType(request.getType());
        String providerMethod = type == PaymentType.DEPOSIT ? applicableProviderMethod(request) : null;
        int inserted = paymentRepository.insertNew(paymentKey, request.getUserUid(), type.name(),
                request.getAmount(), request.getCurrencyCode(), textOf(request.getPaymentMethodId()));
        Payment payment = paymentOf(paymentKey);
        if (inserted == 0) {
            return repeat(payment, request);
        }
        return new PaymentCreationResult(callProvider(payment, providerMethod), true);
    }

    // one DB transaction under the row lock: a late provider answer waits and then finds the status changed
    @Transactional
    public void applyOutcome(PaymentStatusUpdated event) {
        UUID paymentKey = event.getPaymentKey();
        Payment payment = paymentRepository.findByPaymentKeyForUpdate(paymentKey)
                .orElseThrow(() -> new PaymentServiceException(ErrorCode.PAYMENT_NOT_FOUND,
                        "No payment with paymentKey " + paymentKey));
        PaymentStatus outcome = event.getStatus() == PaymentOutcome.SUCCESS ? PaymentStatus.SUCCESS : PaymentStatus.FAILED;
        PaymentStatus current = payment.getStatus();
        if (current == PaymentStatus.NEW || current == PaymentStatus.PENDING) {
            finish(payment, outcome, event);
        } else if (current == outcome) {
            withFields(log.atInfo(), payment).log("A repeated outcome event, nothing changes");
        } else {
            log.atError().addKeyValue(PAYMENT_KEY, paymentKey)
                    .addKeyValue("event_id", event.getEventId())
                    .addKeyValue("code", "PAYMENT_INCONSISTENT")
                    .log("The outcome {} contradicts the payment's final status {}; support settles it",
                            outcome, current);
            metrics.inconsistentAfterCommit();
        }
    }

    private void finish(Payment payment, PaymentStatus outcome, PaymentStatusUpdated event) {
        payment.setStatus(outcome);
        if (outcome == PaymentStatus.SUCCESS && payment.getProviderPaymentId() == null) {
            payment.setProviderPaymentId(event.getProviderPaymentId());
        }
        if (outcome == PaymentStatus.FAILED) {
            payment.setFailureReason(limited(Objects.requireNonNullElse(event.getReason(), NO_REASON)));
        }
        withFields(log.atInfo(), payment).log("The payment got its outcome from the event");
        metrics.finishedAfterCommit(payment.getType(), outcome);
    }

    // a repeat is accepted only with the same data; a NEW row means the previous call broke between the row and
    // the provider's answer, so the provider is called again with the same key
    private PaymentCreationResult repeat(Payment payment, CreatePaymentRequestDto request) {
        if (!hasSameData(payment, request)) {
            log.atError().addKeyValue(PAYMENT_KEY, payment.getPaymentKey())
                    .addKeyValue("code", ErrorCode.PAYMENT_KEY_REUSED.name())
                    .log("The paymentKey came again with other data");
            throw new PaymentServiceException(ErrorCode.PAYMENT_KEY_REUSED);
        }
        if (payment.getStatus() == PaymentStatus.NEW) {
            return new PaymentCreationResult(callProvider(payment, providerMethodOf(payment)), false);
        }
        return new PaymentCreationResult(paymentMapper.toPaymentDto(payment), false);
    }

    private PaymentDto callProvider(Payment payment, String providerMethod) {
        ProviderPaymentRequest providerRequest = new ProviderPaymentRequest(payment.getPaymentKey(),
                payment.getAmount(), payment.getCurrencyCode(), providerMethod);
        ProviderResult result = payment.getType() == PaymentType.DEPOSIT
                ? paymentProviderPort.createPayment(providerRequest)
                : paymentProviderPort.createPayout(providerRequest);
        metrics.created(payment.getType(), result.outcome());
        return switch (result.outcome()) {
            case ACCEPTED -> accepted(payment, result.providerPaymentId());
            case REJECTED -> failed(payment, ErrorCode.PROVIDER_REJECTED);
            case UNKNOWN -> failed(payment, ErrorCode.PROVIDER_UNAVAILABLE);
        };
    }

    // 0 rows: the outcome event came first; it is not overwritten and the payment is returned as it is
    private PaymentDto accepted(Payment payment, UUID providerPaymentId) {
        paymentRepository.markPending(payment.getPaymentKey(), textOf(providerPaymentId));
        Payment current = paymentOf(payment.getPaymentKey());
        withFields(log.atInfo(), current).log("The provider accepted the payment");
        return paymentMapper.toPaymentDto(current);
    }

    private PaymentDto failed(Payment payment, ErrorCode reason) {
        int updated = paymentRepository.markFailed(payment.getPaymentKey(), reason.name());
        if (updated == 0) {
            return paymentMapper.toPaymentDto(paymentOf(payment.getPaymentKey()));
        }
        throw new PaymentServiceException(reason);
    }

    // the provider's name of the chosen method, if the method fits the currency, the country and the amount
    private String applicableProviderMethod(CreatePaymentRequestDto request) {
        return applicableRules(request.getCurrencyCode(), request.getCountry()).stream()
                .filter(rule -> rule.getPaymentMethod().getUid().equals(request.getPaymentMethodId()))
                .filter(rule -> isWithin(request.getAmount(), rule))
                .findFirst()
                .map(rule -> rule.getPaymentMethod().getProviderMethod())
                .orElseThrow(() -> new PaymentServiceException(ErrorCode.PAYMENT_METHOD_NOT_APPLICABLE));
    }

    // the query returns the rule of the country and the rule of every country; per method the country one wins,
    // each method once, in the order of its code
    private List<PaymentMethodRule> applicableRules(String currencyCode, String countryAlpha3) {
        Map<UUID, PaymentMethodRule> ruleByMethod = new LinkedHashMap<>();
        for (PaymentMethodRule rule : paymentMethodRepository.findRulesOfActiveMethods(currencyCode, countryAlpha3)) {
            ruleByMethod.merge(rule.getPaymentMethod().getUid(), rule, PaymentService::countryRuleFirst);
        }
        return List.copyOf(ruleByMethod.values());
    }

    private static PaymentMethodRule countryRuleFirst(PaymentMethodRule first, PaymentMethodRule second) {
        return first.getCountryAlpha3() != null ? first : second;
    }

    private String providerMethodOf(Payment payment) {
        if (payment.getPaymentMethodUid() == null) {
            return null;
        }
        return paymentMethodRepository.findById(payment.getPaymentMethodUid())
                .orElseThrow(() -> new PaymentServiceException(ErrorCode.PAYMENT_METHOD_NOT_APPLICABLE))
                .getProviderMethod();
    }

    // 500 and 500.00 are the same amount
    private boolean hasSameData(Payment payment, CreatePaymentRequestDto request) {
        return payment.getUserUid().equals(request.getUserUid())
                && payment.getType() == paymentMapper.toPaymentType(request.getType())
                && payment.getAmount().compareTo(request.getAmount()) == 0
                && payment.getCurrencyCode().equals(request.getCurrencyCode())
                && Objects.equals(payment.getPaymentMethodUid(), request.getPaymentMethodId());
    }

    private static boolean isWithin(BigDecimal amount, PaymentMethodRule rule) {
        return amount.compareTo(rule.getMinAmount()) >= 0 && amount.compareTo(rule.getMaxAmount()) <= 0;
    }

    private Payment paymentOf(UUID paymentKey) {
        return paymentRepository.findByPaymentKey(paymentKey)
                .orElseThrow(() -> new PaymentServiceException(ErrorCode.PAYMENT_NOT_FOUND));
    }

    private static LoggingEventBuilder withFields(LoggingEventBuilder event, Payment payment) {
        return event.addKeyValue(PAYMENT_KEY, payment.getPaymentKey())
                .addKeyValue(PAYMENT_ID, payment.getPaymentId())
                .addKeyValue(TYPE, payment.getType())
                .addKeyValue(STATUS, payment.getStatus());
    }

    private static String textOf(UUID id) {
        return id == null ? null : id.toString();
    }

    private static String limited(String reason) {
        return reason.length() <= FAILURE_REASON_MAX_LENGTH ? reason : reason.substring(0, FAILURE_REASON_MAX_LENGTH);
    }
}
