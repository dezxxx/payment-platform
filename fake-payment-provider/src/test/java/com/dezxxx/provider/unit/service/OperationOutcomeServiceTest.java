package com.dezxxx.provider.unit.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.dezxxx.provider.api.model.StatusUpdateDto;
import com.dezxxx.provider.entity.Merchant;
import com.dezxxx.provider.entity.OperationStatus;
import com.dezxxx.provider.entity.Payout;
import com.dezxxx.provider.entity.Transaction;
import com.dezxxx.provider.entity.Webhook;
import com.dezxxx.provider.entity.WebhookDirection;
import com.dezxxx.provider.entity.WebhookEventType;
import com.dezxxx.provider.exception.ErrorCode;
import com.dezxxx.provider.exception.ProviderException;
import com.dezxxx.provider.mapper.OperationMapper;
import com.dezxxx.provider.metrics.ProviderMetrics;
import com.dezxxx.provider.repository.PayoutRepository;
import com.dezxxx.provider.repository.TransactionRepository;
import com.dezxxx.provider.repository.WebhookRepository;
import com.dezxxx.provider.service.OperationOutcomeService;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import tools.jackson.databind.json.JsonMapper;

@ExtendWith(MockitoExtension.class)
@DisplayName("OperationOutcomeService: the outcome is set once and queues one webhook to the merchant")
class OperationOutcomeServiceTest {

    private static final UUID OPERATION_UID = UUID.fromString("01a2178e-1782-770d-98fe-c997bac14d8f");

    private static final String URL = "http://merchant/webhook/transaction";

    @Mock
    private TransactionRepository transactionRepository;

    @Mock
    private PayoutRepository payoutRepository;

    @Mock
    private WebhookRepository webhookRepository;

    @Mock
    private ProviderMetrics metrics;

    private OperationOutcomeService service;

    private Merchant merchant;

    @BeforeEach
    void setUp() {
        service = new OperationOutcomeService(transactionRepository, payoutRepository, webhookRepository,
                new OperationMapper(JsonMapper.builder().build()), metrics);
        merchant = new Merchant();
        merchant.setLogin("m_shop");
    }

    @Test
    @DisplayName("given a PENDING deposit, when finishing it with SUCCESS, then one OUTBOUND webhook to its notificationUrl, due now, with its event id, type, outcome and transactionUid in the body, and the counter after commit")
    void queuesOutboundWhenStatusChanges() {
        // given
        Transaction transaction = pendingTransaction();
        when(transactionRepository.finishPending(5L, OperationStatus.SUCCESS, OperationStatus.PENDING)).thenReturn(1);

        // when
        Instant before = Instant.now();
        service.finishTransaction(transaction, OperationStatus.SUCCESS, null);

        // then
        Webhook webhook = savedWebhooks(1).getFirst();
        assertThat(webhook.getDirection()).isEqualTo(WebhookDirection.OUTBOUND);
        assertThat(webhook.getEventType()).isEqualTo(WebhookEventType.TRANSACTION);
        assertThat(webhook.getEntityId()).isEqualTo(5L);
        assertThat(webhook.getMerchant()).isSameAs(merchant);
        assertThat(webhook.getNotificationUrl()).isEqualTo(URL);
        assertThat(webhook.getNextAttemptAt()).isBetween(before, Instant.now().plus(1, ChronoUnit.SECONDS));
        assertThat(webhook.getEventId()).isNotNull();
        assertThat(webhook.getPayload()).contains("\"eventId\":\"" + webhook.getEventId() + "\"",
                "\"type\":\"PAYMENT\"", "\"uid\":\"" + OPERATION_UID + "\"", "\"status\":\"SUCCESS\"",
                "\"transactionUid\":\"order-100\"", "\"occurredAt\"");
        verify(metrics).operationFinishedAfterCommit(WebhookEventType.TRANSACTION, OperationStatus.SUCCESS);
    }

    @Test
    @DisplayName("given a deposit no longer PENDING, when finishing it, then no webhook and no counter: the outcome is set once")
    void ignoresFinishedOperation() {
        // given
        when(transactionRepository.finishPending(5L, OperationStatus.FAILED, OperationStatus.PENDING)).thenReturn(0);

        // when
        service.finishTransaction(pendingTransaction(), OperationStatus.FAILED, "late");

        // then
        verify(webhookRepository, never()).save(any());
        verify(metrics, never()).operationFinishedAfterCommit(any(), any());
    }

    @Test
    @DisplayName("given an incoming FAILED for a PENDING deposit, when applying it, then the INBOUND row keeps the body and the OUTBOUND carries the reason")
    void appliesIncomingTransactionOutcome() {
        // given
        when(transactionRepository.findWithLockByUid(OPERATION_UID)).thenReturn(Optional.of(pendingTransaction()));
        when(transactionRepository.finishPending(5L, OperationStatus.FAILED, OperationStatus.PENDING)).thenReturn(1);
        StatusUpdateDto update = new StatusUpdateDto(OPERATION_UID, StatusUpdateDto.StatusEnum.FAILED).reason("Card declined");

        // when
        service.applyIncomingTransaction(update);

        // then
        List<Webhook> saved = savedWebhooks(2);
        assertThat(saved.get(0).getDirection()).isEqualTo(WebhookDirection.INBOUND);
        assertThat(saved.get(0).getNotificationUrl()).isNull();
        assertThat(saved.get(0).getPayload()).contains("Card declined");
        assertThat(saved.get(1).getDirection()).isEqualTo(WebhookDirection.OUTBOUND);
        assertThat(saved.get(1).getPayload()).contains("\"status\":\"FAILED\"", "\"reason\":\"Card declined\"");
    }

    @Test
    @DisplayName("given an incoming outcome for a payout, when applying it, then the payout is finished with a PAYOUT webhook")
    void appliesIncomingPayoutOutcome() {
        // given
        Payout payout = new Payout();
        payout.setId(9L);
        payout.setUid(OPERATION_UID);
        payout.setMerchant(merchant);
        payout.setNotificationUrl(URL);
        when(payoutRepository.findWithLockByUid(OPERATION_UID)).thenReturn(Optional.of(payout));
        when(payoutRepository.finishPending(9L, OperationStatus.SUCCESS, OperationStatus.PENDING)).thenReturn(1);

        // when
        service.applyIncomingPayout(new StatusUpdateDto(OPERATION_UID, StatusUpdateDto.StatusEnum.SUCCESS));

        // then
        List<Webhook> saved = savedWebhooks(2);
        assertThat(saved).extracting(Webhook::getEventType)
                .containsExactly(WebhookEventType.PAYOUT, WebhookEventType.PAYOUT);
        assertThat(saved.get(1).getPayload()).contains("\"type\":\"PAYOUT\"");
        verify(metrics).operationFinishedAfterCommit(WebhookEventType.PAYOUT, OperationStatus.SUCCESS);
    }

    @Test
    @DisplayName("given an unknown id, when an incoming outcome is applied, then NOT_FOUND and nothing stored")
    void refusesUnknownOperation() {
        // given
        when(transactionRepository.findWithLockByUid(OPERATION_UID)).thenReturn(Optional.empty());

        // when, then
        assertThatThrownBy(() -> service.applyIncomingTransaction(
                new StatusUpdateDto(OPERATION_UID, StatusUpdateDto.StatusEnum.FAILED)))
                .isInstanceOfSatisfying(ProviderException.class,
                        ex -> assertThat(ex.getErrorCode()).isEqualTo(ErrorCode.NOT_FOUND));
        verify(webhookRepository, never()).save(any());
    }

    private Transaction pendingTransaction() {
        Transaction transaction = new Transaction();
        transaction.setId(5L);
        transaction.setUid(OPERATION_UID);
        transaction.setMerchant(merchant);
        transaction.setTransactionUid("order-100");
        transaction.setNotificationUrl(URL);
        transaction.setMetadata(Map.of("userId", "u-1"));
        return transaction;
    }

    private List<Webhook> savedWebhooks(int count) {
        ArgumentCaptor<Webhook> saved = ArgumentCaptor.forClass(Webhook.class);
        verify(webhookRepository, times(count)).save(saved.capture());
        return saved.getAllValues();
    }
}
