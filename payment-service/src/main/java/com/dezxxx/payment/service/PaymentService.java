package com.dezxxx.payment.service;

import com.dezxxx.event.PaymentOutcome;
import com.dezxxx.event.PaymentStatusUpdated;
import com.dezxxx.payment.api.model.CreatePaymentRequestDto;
import com.dezxxx.payment.api.model.PaymentDto;
import com.dezxxx.payment.api.model.PaymentMethodDto;
import com.dezxxx.payment.config.PaymentProperties;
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
import java.time.Instant;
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
    private final PaymentProperties properties;

    // reads
    public List<PaymentMethodDto> findPaymentMethods(String currencyCode, String countryAlpha3) {
        return applicableRules(currencyCode, countryAlpha3).stream()
                .map(paymentMapper::toPaymentMethodDto)
                .toList();
    }

    public PaymentDto findPayment(UUID paymentKey) {
        return paymentMapper.toPaymentDto(paymentOf(paymentKey));
    }

    // create and its repeat
    public PaymentCreationResult create(CreatePaymentRequestDto request) {
        UUID paymentKey = request.getPaymentKey();
        Optional<Payment> existing = paymentRepository.findByPaymentKey(paymentKey);
        if (existing.isPresent()) {
            return repeat(existing.get(), request);
        }
        PaymentType type = paymentMapper.toPaymentType(request.getType());
        String providerMethod = type == PaymentType.DEPOSIT ? applicableProviderMethod(request) : null;
        Instant firstCheckAt = Instant.now().plus(properties.reconciliation().firstCheckDelay());
        int inserted = paymentRepository.insertNew(paymentKey, request.getUserUid(), type.name(),
                request.getAmount(), request.getCurrencyCode(), textOf(request.getPaymentMethodId()), firstCheckAt);
        Payment payment = paymentOf(paymentKey);
        if (inserted == 0) {
            return repeat(payment, request);
        }
        return callProvider(payment, providerMethod, true);
    }

    private PaymentCreationResult repeat(Payment payment, CreatePaymentRequestDto request) {
        if (!hasSameData(payment, request)) {
            log.atError().addKeyValue(PAYMENT_KEY, payment.getPaymentKey())
                    .addKeyValue("code", ErrorCode.PAYMENT_KEY_REUSED.name())
                    .log("The paymentKey came again with other data");
            throw new PaymentServiceException(ErrorCode.PAYMENT_KEY_REUSED);
        }
        if (payment.getStatus() == PaymentStatus.NEW) {
            return callProvider(payment, providerMethodOf(payment), false);
        }
        return existing(payment);
    }

    private boolean hasSameData(Payment payment, CreatePaymentRequestDto request) {
        return payment.getUserUid().equals(request.getUserUid())
                && payment.getType() == paymentMapper.toPaymentType(request.getType())
                && payment.getAmount().compareTo(request.getAmount()) == 0
                && payment.getCurrencyCode().equals(request.getCurrencyCode())
                && Objects.equals(payment.getPaymentMethodUid(), request.getPaymentMethodId());
    }

    // payment method check
    private String applicableProviderMethod(CreatePaymentRequestDto request) {
        return applicableRules(request.getCurrencyCode(), request.getCountry()).stream()
                .filter(rule -> rule.getPaymentMethod().getUid().equals(request.getPaymentMethodId()))
                .filter(rule -> isWithin(request.getAmount(), rule))
                .findFirst()
                .map(rule -> rule.getPaymentMethod().getProviderMethod())
                .orElseThrow(() -> new PaymentServiceException(ErrorCode.PAYMENT_METHOD_NOT_APPLICABLE));
    }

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

    private static boolean isWithin(BigDecimal amount, PaymentMethodRule rule) {
        return amount.compareTo(rule.getMinAmount()) >= 0 && amount.compareTo(rule.getMaxAmount()) <= 0;
    }

    private String providerMethodOf(Payment payment) {
        if (payment.getPaymentMethodUid() == null) {
            return null;
        }
        return paymentMethodRepository.findById(payment.getPaymentMethodUid())
                .orElseThrow(() -> new PaymentServiceException(ErrorCode.PAYMENT_METHOD_NOT_APPLICABLE))
                .getProviderMethod();
    }

    // provider call and its outcome
    private PaymentCreationResult callProvider(Payment payment, String providerMethod, boolean rowCreatedNow) {
        ProviderResult result = createAtProvider(payment, providerMethod);
        metrics.created(payment.getType(), result.outcome());
        return switch (result.outcome()) {
            case ACCEPTED -> accepted(payment, result.providerPaymentId(), rowCreatedNow);
            case REJECTED -> failed(payment, ErrorCode.PROVIDER_REJECTED);
            case UNREACHED -> rowCreatedNow ? failed(payment, ErrorCode.PROVIDER_UNAVAILABLE) : outcomeUnknown(payment);
            case UNKNOWN -> outcomeUnknown(payment);
        };
    }

    private ProviderResult createAtProvider(Payment payment, String providerMethod) {
        ProviderPaymentRequest providerRequest = new ProviderPaymentRequest(payment.getPaymentKey(),
                payment.getAmount(), payment.getCurrencyCode(), providerMethod);
        return payment.getType() == PaymentType.DEPOSIT
                ? paymentProviderPort.createPayment(providerRequest)
                : paymentProviderPort.createPayout(providerRequest);
    }

    private PaymentCreationResult accepted(Payment payment, UUID providerPaymentId, boolean rowCreatedNow) {
        paymentRepository.markPending(payment.getPaymentKey(), textOf(providerPaymentId));
        Payment current = paymentOf(payment.getPaymentKey());
        withFields(log.atInfo(), current).log("The provider accepted the payment");
        return new PaymentCreationResult(paymentMapper.toPaymentDto(current),
                rowCreatedNow ? PaymentCreationResult.Kind.CREATED : PaymentCreationResult.Kind.EXISTING);
    }

    private PaymentCreationResult failed(Payment payment, ErrorCode reason) {
        int updated = paymentRepository.markFailed(payment.getPaymentKey(), reason.name());
        if (updated == 0) {
            return existing(paymentOf(payment.getPaymentKey()));
        }
        withFields(log.atWarn(), payment).addKeyValue("code", reason.name())
                .log("The payment is FAILED: {}", reason.getDefaultMessage());
        throw new PaymentServiceException(reason);
    }

    private PaymentCreationResult outcomeUnknown(Payment payment) {
        Payment current = paymentOf(payment.getPaymentKey());
        if (current.getStatus() != PaymentStatus.NEW) {
            return existing(current);
        }
        withFields(log.atWarn(), current).log("The provider's outcome is unknown, the payment stays NEW");
        return new PaymentCreationResult(paymentMapper.toPaymentDto(current),
                PaymentCreationResult.Kind.OUTCOME_UNKNOWN);
    }

    private PaymentCreationResult existing(Payment payment) {
        return new PaymentCreationResult(paymentMapper.toPaymentDto(payment), PaymentCreationResult.Kind.EXISTING);
    }

    // reconciliation
    public void recheckAtProvider(Payment payment) {
        ProviderResult result = createAtProvider(payment, providerMethodOf(payment));
        switch (result.outcome()) {
            case ACCEPTED -> {
                if (paymentRepository.markPending(payment.getPaymentKey(), textOf(result.providerPaymentId())) == 1) {
                    metrics.reconciled(payment.getType(), result.outcome());
                    withFields(log.atInfo(), payment).log("The provider holds the payment, found on a check");
                } else {
                    logChangedDuringCheck(payment);
                }
            }
            case REJECTED -> {
                if (paymentRepository.markFailed(payment.getPaymentKey(), ErrorCode.PROVIDER_REJECTED.name()) == 1) {
                    metrics.reconciled(payment.getType(), result.outcome());
                    withFields(log.atError(), payment).addKeyValue("code", "PAYMENT_RECONCILE_REJECTED")
                            .log("The provider refused the payment on a check; the transaction stays PENDING, "
                                    + "support cancels it");
                } else {
                    logChangedDuringCheck(payment);
                }
            }
            case UNREACHED, UNKNOWN -> {
                metrics.reconciled(payment.getType(), result.outcome());
                logStillUnknown(payment);
            }
        }
    }

    private void logStillUnknown(Payment payment) {
        int checksDone = payment.getCheckAttempts() + 1;
        if (checksDone >= properties.reconciliation().maxChecks()) {
            withFields(log.atError(), payment).addKeyValue("check_attempts", checksDone)
                    .addKeyValue("code", "PAYMENT_CHECKS_USED_UP")
                    .log("The payment's outcome is unknown after the last check, it stays NEW; support asks the "
                            + "provider by externalId = payment_key");
        } else {
            withFields(log.atWarn(), payment).addKeyValue("check_attempts", checksDone)
                    .log("The payment's outcome is still unknown");
        }
    }

    private static void logChangedDuringCheck(Payment payment) {
        withFields(log.atInfo(), payment).log("The payment got its outcome while it was checked, the check changes "
                + "nothing");
    }

    // outcome from Kafka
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
        if (payment.getProviderPaymentId() == null) {
            payment.setProviderPaymentId(event.getProviderPaymentId());
        }
        if (outcome == PaymentStatus.FAILED) {
            payment.setFailureReason(limited(Objects.requireNonNullElse(event.getReason(), NO_REASON)));
        }
        withFields(log.atInfo(), payment).log("The payment got its outcome from the event");
        metrics.finishedAfterCommit(payment.getType(), outcome);
    }

    private static String limited(String reason) {
        return reason.length() <= FAILURE_REASON_MAX_LENGTH ? reason : reason.substring(0, FAILURE_REASON_MAX_LENGTH);
    }

    // shared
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
}
