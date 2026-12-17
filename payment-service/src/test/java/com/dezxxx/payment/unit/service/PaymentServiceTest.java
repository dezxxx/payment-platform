package com.dezxxx.payment.unit.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.dezxxx.event.PaymentOutcome;
import com.dezxxx.event.PaymentStatusUpdated;
import com.dezxxx.payment.api.model.CreatePaymentRequestDto;
import com.dezxxx.payment.api.model.PaymentMethodDto;
import com.dezxxx.payment.api.model.PaymentStatusDto;
import com.dezxxx.payment.api.model.PaymentTypeDto;
import com.dezxxx.payment.config.PaymentProperties;
import com.dezxxx.payment.entity.Payment;
import com.dezxxx.payment.entity.PaymentMethod;
import com.dezxxx.payment.entity.PaymentMethodRule;
import com.dezxxx.payment.entity.PaymentStatus;
import com.dezxxx.payment.entity.PaymentType;
import com.dezxxx.payment.exception.ErrorCode;
import com.dezxxx.payment.exception.PaymentServiceException;
import com.dezxxx.payment.mapper.PaymentMapper;
import com.dezxxx.payment.metrics.PaymentMetrics;
import com.dezxxx.payment.provider.PaymentProviderPort;
import com.dezxxx.payment.provider.ProviderResult;
import com.dezxxx.payment.repository.PaymentMethodRepository;
import com.dezxxx.payment.repository.PaymentRepository;
import com.dezxxx.payment.service.PaymentCreationResult;
import com.dezxxx.payment.service.PaymentService;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
@DisplayName("PaymentService: the method rules, a repeated key and the outcome event")
class PaymentServiceTest {

    private static final UUID TRANSACTION_UID = UUID.fromString("01a2178e-1782-770d-98fe-c997bac14d8f");
    private static final UUID USER_UID = UUID.fromString("01a2178e-1782-770d-98fe-c997bac14d90");
    private static final UUID EXTERNAL_ID = UUID.fromString("01a2178e-1782-770d-98fe-c997bac14d92");
    private static final UUID CARD_UID = UUID.fromString("00000000-0000-0000-0000-000000000002");
    private static final UUID BANK_TRANSFER_UID = UUID.fromString("00000000-0000-0000-0000-000000000001");

    private static final PaymentProperties PROPERTIES = new PaymentProperties(
            new PaymentProperties.Provider("http://provider", "m_shop", "sk", Duration.ofSeconds(1),
                    Duration.ofSeconds(2), new PaymentProperties.Retry(2, Duration.ZERO)),
            new PaymentProperties.Notification("http://collector/api/v1/webhooks/fake-payment-provider"),
            new PaymentProperties.Reconciliation(Duration.ofSeconds(5), 50, Duration.ofSeconds(10),
                    Duration.ofMinutes(3), Duration.ofMinutes(10), 4),
            new PaymentProperties.Kafka("payment.status.updated.payment-service.dlt", 3, Duration.ofSeconds(1)),
            new PaymentProperties.Metrics(Duration.ofSeconds(15)));

    @Mock
    private PaymentRepository paymentRepository;

    @Mock
    private PaymentMethodRepository paymentMethodRepository;

    @Mock
    private PaymentProviderPort paymentProviderPort;

    @Mock
    private PaymentMetrics metrics;

    private PaymentService paymentService;

    @BeforeEach
    void setUp() {
        paymentService = new PaymentService(paymentRepository, paymentMethodRepository, paymentProviderPort,
                new PaymentMapper(), metrics, PROPERTIES);
    }

    @Test
    @DisplayName("given CARD has a UAH rule for every country and one for UKR, when listing methods for UAH and UKR, then CARD once with the UKR limits")
    void countryRuleWins() {
        // given
        PaymentMethod card = method(CARD_UID, "CARD");
        List<PaymentMethodRule> rules = List.of(rule(card, null, "10.00", "10000.00"),
                rule(card, "UKR", "10.00", "5000.00"));
        when(paymentMethodRepository.findRulesOfActiveMethods("UAH", "UKR")).thenReturn(rules);

        // when
        List<PaymentMethodDto> methods = paymentService.findPaymentMethods("UAH", "UKR");

        // then
        assertThat(methods).hasSize(1);
        assertThat(methods.getFirst().getCode()).isEqualTo("CARD");
        assertThat(methods.getFirst().getMaxAmount()).isEqualByComparingTo("5000.00");
    }

    @Test
    @DisplayName("given CARD has only a rule for every country, when listing methods for USD and DEU, then that rule applies")
    void ruleForEveryCountryApplies() {
        // given
        PaymentMethod card = method(CARD_UID, "CARD");
        List<PaymentMethodRule> rules = List.of(rule(card, null, "1.00", "10000.00"));
        when(paymentMethodRepository.findRulesOfActiveMethods("USD", "DEU")).thenReturn(rules);

        // when
        List<PaymentMethodDto> methods = paymentService.findPaymentMethods("USD", "DEU");

        // then
        assertThat(methods).singleElement().satisfies(method -> {
            assertThat(method.getCode()).isEqualTo("CARD");
            assertThat(method.getMinAmount()).isEqualByComparingTo("1.00");
        });
    }

    @Test
    @DisplayName("given no rule for the currency, when listing methods, then an empty list")
    void noRuleNoMethods() {
        // given
        when(paymentMethodRepository.findRulesOfActiveMethods("ILS", "ISR")).thenReturn(List.of());

        // when
        List<PaymentMethodDto> methods = paymentService.findPaymentMethods("ILS", "ISR");

        // then
        assertThat(methods).isEmpty();
    }

    @Test
    @DisplayName("given a deposit above the method's limit, when creating it, then 409 PAYMENT_METHOD_NOT_APPLICABLE, no row and no provider call")
    void depositAboveLimitIsNotApplicable() {
        // given
        PaymentMethod card = method(CARD_UID, "CARD");
        List<PaymentMethodRule> rules = List.of(rule(card, "UKR", "10.00", "5000.00"));
        when(paymentRepository.findByTransactionUid(TRANSACTION_UID)).thenReturn(Optional.empty());
        when(paymentMethodRepository.findRulesOfActiveMethods("UAH", "UKR")).thenReturn(rules);

        // when, then
        assertThatThrownBy(() -> paymentService.create(deposit("6000.00")))
                .isInstanceOf(PaymentServiceException.class)
                .extracting("errorCode").isEqualTo(ErrorCode.PAYMENT_METHOD_NOT_APPLICABLE);
        verify(paymentRepository, never()).insertNew(any(), any(), anyString(), any(), anyString(), any(), any());
        verifyNoInteractions(paymentProviderPort);
    }

    @Test
    @DisplayName("given a deposit with a method that has no rule for the country, when creating it, then 409 PAYMENT_METHOD_NOT_APPLICABLE")
    void methodWithoutRuleIsNotApplicable() {
        // given
        List<PaymentMethodRule> rules = List.of(rule(method(BANK_TRANSFER_UID, "BANK_TRANSFER"),
                "UKR", "100.00", "100000.00"));
        when(paymentRepository.findByTransactionUid(TRANSACTION_UID)).thenReturn(Optional.empty());
        when(paymentMethodRepository.findRulesOfActiveMethods("UAH", "UKR")).thenReturn(rules);

        // when, then
        assertThatThrownBy(() -> paymentService.create(deposit("500.00")))
                .isInstanceOf(PaymentServiceException.class)
                .extracting("errorCode").isEqualTo(ErrorCode.PAYMENT_METHOD_NOT_APPLICABLE);
        verifyNoInteractions(paymentProviderPort);
    }

    @Test
    @DisplayName("given a PENDING payment with this key, when the same request comes again, then the stored payment as EXISTING, no provider call and no rule check")
    void repeatReturnsStoredPayment() {
        // given
        when(paymentRepository.findByTransactionUid(TRANSACTION_UID))
                .thenReturn(Optional.of(payment(PaymentStatus.PENDING, "500.00")));

        // when
        PaymentCreationResult result = paymentService.create(deposit("500.00"));

        // then
        assertThat(result.kind()).isEqualTo(PaymentCreationResult.Kind.EXISTING);
        assertThat(result.payment().getStatus()).isEqualTo(PaymentStatusDto.PENDING);
        verifyNoInteractions(paymentProviderPort, paymentMethodRepository);
    }

    @Test
    @DisplayName("given a payment with this key, when the key comes with another amount, then 409 TRANSACTION_UID_REUSED")
    void keyWithOtherDataIsReused() {
        // given
        when(paymentRepository.findByTransactionUid(TRANSACTION_UID))
                .thenReturn(Optional.of(payment(PaymentStatus.PENDING, "500.00")));

        // when, then
        assertThatThrownBy(() -> paymentService.create(deposit("700.00")))
                .isInstanceOf(PaymentServiceException.class)
                .extracting("errorCode").isEqualTo(ErrorCode.TRANSACTION_UID_REUSED);
        verifyNoInteractions(paymentProviderPort);
    }

    @Test
    @DisplayName("given a payment with this key, when the key comes from another user with the same data, then 409 TRANSACTION_UID_REUSED, never the other user's payment")
    void keyOfAnotherUserIsReused() {
        // given
        Payment payment = payment(PaymentStatus.PENDING, "500.00");
        payment.setUserUid(UUID.randomUUID());
        when(paymentRepository.findByTransactionUid(TRANSACTION_UID)).thenReturn(Optional.of(payment));

        // when, then
        assertThatThrownBy(() -> paymentService.create(deposit("500.00")))
                .isInstanceOf(PaymentServiceException.class)
                .extracting("errorCode").isEqualTo(ErrorCode.TRANSACTION_UID_REUSED);
        verifyNoInteractions(paymentProviderPort);
    }

    @Test
    @DisplayName("given 500 and 500.00, when comparing a repeat, then the same amount")
    void amountScaleDoesNotMatter() {
        // given
        when(paymentRepository.findByTransactionUid(TRANSACTION_UID))
                .thenReturn(Optional.of(payment(PaymentStatus.SUCCESS, "500.0000")));

        // when
        PaymentCreationResult result = paymentService.create(deposit("500"));

        // then
        assertThat(result.kind()).isEqualTo(PaymentCreationResult.Kind.EXISTING);
    }

    @Test
    @DisplayName("given a PENDING payment, when the event says SUCCESS, then SUCCESS and payment.finished after commit")
    void successForPending() {
        // given
        Payment payment = payment(PaymentStatus.PENDING, "500.00");
        payment.setExternalId(EXTERNAL_ID);
        when(paymentRepository.findByTransactionUidForUpdate(TRANSACTION_UID)).thenReturn(Optional.of(payment));

        // when
        paymentService.applyOutcome(event(PaymentOutcome.SUCCESS, null));

        // then
        assertThat(payment.getStatus()).isEqualTo(PaymentStatus.SUCCESS);
        verify(metrics).finishedAfterCommit(PaymentType.DEPOSIT, PaymentStatus.SUCCESS);
    }

    @Test
    @DisplayName("given a NEW payment, when the event says SUCCESS, then SUCCESS with the provider's id from the event")
    void successForNewTakesProviderId() {
        // given
        Payment payment = payment(PaymentStatus.NEW, "500.00");
        when(paymentRepository.findByTransactionUidForUpdate(TRANSACTION_UID)).thenReturn(Optional.of(payment));

        // when
        paymentService.applyOutcome(event(PaymentOutcome.SUCCESS, null));

        // then
        assertThat(payment.getStatus()).isEqualTo(PaymentStatus.SUCCESS);
        assertThat(payment.getExternalId()).isEqualTo(EXTERNAL_ID);
    }

    @Test
    @DisplayName("given a PENDING payment, when the event says FAILED with a reason longer than the column, then FAILED with the reason cut to 64")
    void failedKeepsShortenedReason() {
        // given
        Payment payment = payment(PaymentStatus.PENDING, "500.00");
        when(paymentRepository.findByTransactionUidForUpdate(TRANSACTION_UID)).thenReturn(Optional.of(payment));

        // when
        paymentService.applyOutcome(event(PaymentOutcome.FAILED, "X".repeat(100)));

        // then
        assertThat(payment.getStatus()).isEqualTo(PaymentStatus.FAILED);
        assertThat(payment.getFailureReason()).hasSize(64);
        verify(metrics).finishedAfterCommit(PaymentType.DEPOSIT, PaymentStatus.FAILED);
    }

    @Test
    @DisplayName("given a SUCCESS payment, when SUCCESS comes again, then nothing changes and nothing is counted")
    void repeatedOutcomeChangesNothing() {
        // given
        Payment payment = payment(PaymentStatus.SUCCESS, "500.00");
        when(paymentRepository.findByTransactionUidForUpdate(TRANSACTION_UID)).thenReturn(Optional.of(payment));

        // when
        paymentService.applyOutcome(event(PaymentOutcome.SUCCESS, null));

        // then
        assertThat(payment.getStatus()).isEqualTo(PaymentStatus.SUCCESS);
        verify(metrics, never()).finishedAfterCommit(any(), any());
        verify(metrics, never()).inconsistentAfterCommit();
    }

    @Test
    @DisplayName("given a FAILED payment, when SUCCESS comes, then the status stays FAILED and payment.inconsistent is counted")
    void oppositeOutcomeIsInconsistent() {
        // given
        Payment payment = payment(PaymentStatus.FAILED, "500.00");
        when(paymentRepository.findByTransactionUidForUpdate(TRANSACTION_UID)).thenReturn(Optional.of(payment));

        // when
        paymentService.applyOutcome(event(PaymentOutcome.SUCCESS, null));

        // then
        assertThat(payment.getStatus()).isEqualTo(PaymentStatus.FAILED);
        verify(metrics).inconsistentAfterCommit();
    }

    @Test
    @DisplayName("given a PENDING payment keeping another provider id, when SUCCESS comes, then PROVIDER_PAYMENT_MISMATCH: the status and the id stay, nothing is counted")
    void otherProviderPaymentChangesNothing() {
        // given
        UUID storedExternalId = UUID.randomUUID();
        Payment payment = payment(PaymentStatus.PENDING, "500.00");
        payment.setExternalId(storedExternalId);
        when(paymentRepository.findByTransactionUidForUpdate(TRANSACTION_UID)).thenReturn(Optional.of(payment));

        // when, then
        assertThatThrownBy(() -> paymentService.applyOutcome(event(PaymentOutcome.SUCCESS, null)))
                .isInstanceOf(PaymentServiceException.class)
                .extracting("errorCode").isEqualTo(ErrorCode.PROVIDER_PAYMENT_MISMATCH);
        assertThat(payment.getStatus()).isEqualTo(PaymentStatus.PENDING);
        assertThat(payment.getExternalId()).isEqualTo(storedExternalId);
        verify(metrics, never()).finishedAfterCommit(any(), any());
    }

    @Test
    @DisplayName("given no payment with the key, when an event comes, then PAYMENT_NOT_FOUND: the error handler sends it to the dead letters at once")
    void unknownPaymentFails() {
        // given
        when(paymentRepository.findByTransactionUidForUpdate(TRANSACTION_UID)).thenReturn(Optional.empty());

        // when, then
        assertThatThrownBy(() -> paymentService.applyOutcome(event(PaymentOutcome.SUCCESS, null)))
                .isInstanceOf(PaymentServiceException.class)
                .extracting("errorCode").isEqualTo(ErrorCode.PAYMENT_NOT_FOUND);
    }

    @Test
    @DisplayName("given the provider rejects a new withdrawal, when creating it, then FAILED PROVIDER_REJECTED and 502")
    void rejectedWithdrawalFails() {
        // given
        when(paymentRepository.findByTransactionUid(TRANSACTION_UID))
                .thenReturn(Optional.empty(), Optional.of(withdrawalPayment()));
        when(paymentRepository.insertNew(any(), any(), anyString(), any(), anyString(), any(), any())).thenReturn(1);
        when(paymentProviderPort.createPayout(any())).thenReturn(ProviderResult.rejected());
        when(paymentRepository.markFailedBeforeChecks(TRANSACTION_UID, ErrorCode.PROVIDER_REJECTED.name())).thenReturn(1);

        // when, then
        assertThatThrownBy(() -> paymentService.create(withdrawal()))
                .isInstanceOf(PaymentServiceException.class)
                .extracting("errorCode").isEqualTo(ErrorCode.PROVIDER_REJECTED);
        verify(metrics).created(PaymentType.WITHDRAWAL, ProviderResult.Outcome.REJECTED);
        verifyNoInteractions(paymentMethodRepository);
    }

    @Test
    @DisplayName("given a new withdrawal and no attempt reached the provider, when creating it, then FAILED PROVIDER_UNAVAILABLE and 503: nothing was created there")
    void unreachedNewWithdrawalFails() {
        // given
        when(paymentRepository.findByTransactionUid(TRANSACTION_UID))
                .thenReturn(Optional.empty(), Optional.of(withdrawalPayment()));
        when(paymentRepository.insertNew(any(), any(), anyString(), any(), anyString(), any(), any())).thenReturn(1);
        when(paymentProviderPort.createPayout(any())).thenReturn(ProviderResult.unreached());
        when(paymentRepository.markFailedBeforeChecks(TRANSACTION_UID, ErrorCode.PROVIDER_UNAVAILABLE.name())).thenReturn(1);

        // when, then
        assertThatThrownBy(() -> paymentService.create(withdrawal()))
                .isInstanceOf(PaymentServiceException.class)
                .extracting("errorCode").isEqualTo(ErrorCode.PROVIDER_UNAVAILABLE);
    }

    @Test
    @DisplayName("given a new withdrawal and the provider gave no result, when creating it, then OUTCOME_UNKNOWN with the payment NEW, nothing marked, the first check 10 s ahead")
    void unknownOutcomeLeavesNew() {
        // given
        when(paymentRepository.findByTransactionUid(TRANSACTION_UID))
                .thenReturn(Optional.empty(), Optional.of(withdrawalPayment()));
        when(paymentRepository.insertNew(any(), any(), anyString(), any(), anyString(), any(), any())).thenReturn(1);
        when(paymentProviderPort.createPayout(any())).thenReturn(ProviderResult.unknown());
        Instant before = Instant.now();

        // when
        PaymentCreationResult result = paymentService.create(withdrawal());

        // then
        assertThat(result.kind()).isEqualTo(PaymentCreationResult.Kind.OUTCOME_UNKNOWN);
        assertThat(result.payment().getStatus()).isEqualTo(PaymentStatusDto.NEW);
        verify(paymentRepository, never()).markFailedBeforeChecks(any(), any());
        ArgumentCaptor<Instant> firstCheckAt = ArgumentCaptor.forClass(Instant.class);
        verify(paymentRepository).insertNew(any(), any(), anyString(), any(), anyString(), any(), firstCheckAt.capture());
        assertThat(firstCheckAt.getValue()).isAfterOrEqualTo(before.plusSeconds(10));
    }

    @Test
    @DisplayName("given a NEW row from an earlier call, when the same request comes again, then OUTCOME_UNKNOWN without a provider call: only the reconciliation asks")
    void repeatOfNewDoesNotCallProvider() {
        // given
        Payment stored = withdrawalPayment();
        when(paymentRepository.findByTransactionUid(TRANSACTION_UID)).thenReturn(Optional.of(stored));

        // when
        PaymentCreationResult result = paymentService.create(withdrawal());

        // then
        assertThat(result.kind()).isEqualTo(PaymentCreationResult.Kind.OUTCOME_UNKNOWN);
        verifyNoInteractions(paymentProviderPort);
    }

    @Test
    @DisplayName("given a PENDING payment on a check, when the provider shows FAILED, then FAILED and payment.finished: the notification was lost")
    void recheckPendingFinishes() {
        // given
        Payment stored = withdrawalPayment();
        stored.setStatus(PaymentStatus.PENDING);
        stored.setExternalId(EXTERNAL_ID);
        when(paymentProviderPort.findPayoutOutcome(EXTERNAL_ID)).thenReturn(Optional.of(PaymentStatus.FAILED));
        when(paymentRepository.finishPending(TRANSACTION_UID, "FAILED", "NO_REASON")).thenReturn(1);

        // when
        paymentService.recheckAtProvider(stored);

        // then
        verify(metrics).finished(PaymentType.WITHDRAWAL, PaymentStatus.FAILED);
        verify(paymentProviderPort, never()).createPayout(any());
    }

    @Test
    @DisplayName("given a PENDING payment on a check, when the provider has no final status, then nothing is written")
    void recheckPendingWaits() {
        // given
        Payment stored = payment(PaymentStatus.PENDING, "500.00");
        stored.setExternalId(EXTERNAL_ID);
        when(paymentProviderPort.findPaymentOutcome(EXTERNAL_ID)).thenReturn(Optional.empty());

        // when
        paymentService.recheckAtProvider(stored);

        // then
        verifyNoInteractions(paymentRepository, metrics);
    }

    @Test
    @DisplayName("given a NEW payment on a check, when the provider answers 200, then PENDING with its id and payment.reconcile{accepted}")
    void recheckAccepted() {
        // given
        Payment stored = withdrawalPayment();
        when(paymentProviderPort.createPayout(any())).thenReturn(ProviderResult.accepted(EXTERNAL_ID));
        when(paymentRepository.markPending(eq(TRANSACTION_UID), eq(EXTERNAL_ID.toString()), any())).thenReturn(1);

        // when
        paymentService.recheckAtProvider(stored);

        // then
        verify(paymentRepository).markPending(eq(TRANSACTION_UID), eq(EXTERNAL_ID.toString()), any());
        verify(metrics).reconciled(PaymentType.WITHDRAWAL, ProviderResult.Outcome.ACCEPTED);
    }

    @Test
    @DisplayName("given a NEW payment on a check, when the provider refuses it, then FAILED PROVIDER_REJECTED and payment.reconcile{rejected}")
    void recheckRejected() {
        // given
        Payment stored = withdrawalPayment();
        when(paymentProviderPort.createPayout(any())).thenReturn(ProviderResult.rejected());
        when(paymentRepository.markFailed(TRANSACTION_UID, ErrorCode.PROVIDER_REJECTED.name())).thenReturn(1);

        // when
        paymentService.recheckAtProvider(stored);

        // then
        verify(paymentRepository).markFailed(TRANSACTION_UID, ErrorCode.PROVIDER_REJECTED.name());
        verify(metrics).reconciled(PaymentType.WITHDRAWAL, ProviderResult.Outcome.REJECTED);
    }

    @Test
    @DisplayName("given a payment the webhook finished during the check, when the provider refuses it, then nothing is counted: the row did not change")
    void recheckAfterWebhookCountsNothing() {
        // given
        Payment stored = withdrawalPayment();
        when(paymentProviderPort.createPayout(any())).thenReturn(ProviderResult.rejected());
        when(paymentRepository.markFailed(TRANSACTION_UID, ErrorCode.PROVIDER_REJECTED.name())).thenReturn(0);

        // when
        paymentService.recheckAtProvider(stored);

        // then
        verify(metrics, never()).reconciled(any(), any());
    }

    @Test
    @DisplayName("given a NEW payment on a check, when the outcome is unknown again, then nothing is written")
    void recheckUnknownWritesNothing() {
        // given
        Payment stored = withdrawalPayment();
        when(paymentProviderPort.createPayout(any())).thenReturn(ProviderResult.unknown());

        // when
        paymentService.recheckAtProvider(stored);

        // then
        verify(paymentRepository, never()).markPending(any(), any(), any());
        verify(paymentRepository, never()).markFailed(any(), any());
    }

    private static PaymentMethod method(UUID uid, String code) {
        PaymentMethod method = mock(PaymentMethod.class);
        lenient().when(method.getUid()).thenReturn(uid);
        lenient().when(method.getCode()).thenReturn(code);
        lenient().when(method.getName()).thenReturn(code);
        lenient().when(method.getProviderMethod()).thenReturn(code);
        return method;
    }

    private static PaymentMethodRule rule(PaymentMethod method, String country, String min, String max) {
        PaymentMethodRule rule = mock(PaymentMethodRule.class);
        lenient().when(rule.getPaymentMethod()).thenReturn(method);
        lenient().when(rule.getCountryAlpha3()).thenReturn(country);
        lenient().when(rule.getCurrencyCode()).thenReturn("UAH");
        lenient().when(rule.getMinAmount()).thenReturn(new BigDecimal(min));
        lenient().when(rule.getMaxAmount()).thenReturn(new BigDecimal(max));
        return rule;
    }

    private static CreatePaymentRequestDto deposit(String amount) {
        return new CreatePaymentRequestDto(TRANSACTION_UID, USER_UID, PaymentTypeDto.DEPOSIT, new BigDecimal(amount), "UAH")
                .paymentMethodId(CARD_UID)
                .country("UKR");
    }

    private static CreatePaymentRequestDto withdrawal() {
        return new CreatePaymentRequestDto(TRANSACTION_UID, USER_UID, PaymentTypeDto.WITHDRAWAL, new BigDecimal("500.00"),
                "UAH");
    }

    private static Payment payment(PaymentStatus status, String amount) {
        Payment payment = new Payment();
        payment.setPaymentId(UUID.randomUUID());
        payment.setTransactionUid(TRANSACTION_UID);
        payment.setUserUid(USER_UID);
        payment.setType(PaymentType.DEPOSIT);
        payment.setStatus(status);
        payment.setAmount(new BigDecimal(amount));
        payment.setCurrencyCode("UAH");
        payment.setPaymentMethodUid(CARD_UID);
        payment.setCreatedAt(Instant.now());
        payment.setUpdatedAt(Instant.now());
        return payment;
    }

    private static Payment withdrawalPayment() {
        Payment payment = payment(PaymentStatus.NEW, "500.00");
        payment.setType(PaymentType.WITHDRAWAL);
        payment.setPaymentMethodUid(null);
        return payment;
    }

    private static PaymentStatusUpdated event(PaymentOutcome outcome, String reason) {
        return PaymentStatusUpdated.newBuilder()
                .setEventId(UUID.randomUUID())
                .setTransactionUid(TRANSACTION_UID)
                .setExternalId(EXTERNAL_ID)
                .setStatus(outcome)
                .setReason(reason)
                .setOccurredAt(Instant.now())
                .build();
    }
}
