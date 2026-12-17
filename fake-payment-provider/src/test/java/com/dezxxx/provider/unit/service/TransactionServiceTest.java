package com.dezxxx.provider.unit.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.dezxxx.provider.api.model.TransactionDto;
import com.dezxxx.provider.api.model.TransactionRequestDto;
import com.dezxxx.provider.api.model.TransactionRequestDto.MethodEnum;
import com.dezxxx.provider.config.PaymentMethodProperties;
import com.dezxxx.provider.config.PaymentMethodProperties.MethodRule;
import com.dezxxx.provider.entity.Merchant;
import com.dezxxx.provider.entity.OperationStatus;
import com.dezxxx.provider.entity.PaymentMethod;
import com.dezxxx.provider.entity.Transaction;
import com.dezxxx.provider.exception.ErrorCode;
import com.dezxxx.provider.exception.ProviderException;
import com.dezxxx.provider.mapper.OperationMapper;
import com.dezxxx.provider.repository.TransactionRepository;
import com.dezxxx.provider.service.AcceptedOperation;
import com.dezxxx.provider.service.MerchantService;
import com.dezxxx.provider.service.TransactionService;
import com.dezxxx.provider.simulator.PaymentMethodRules;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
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
import org.springframework.data.domain.Pageable;
import tools.jackson.databind.json.JsonMapper;

@ExtendWith(MockitoExtension.class)
@DisplayName("TransactionService: limit, idempotent create, reading only own deposits")
class TransactionServiceTest {

    private static final String URL = "http://merchant/webhook/transaction";

    @Mock
    private TransactionRepository transactionRepository;

    @Mock
    private MerchantService merchantService;

    private TransactionService service;

    private Merchant merchant;

    @BeforeEach
    void setUp() {
        // a non-default limit: the service must use the configured one
        PaymentMethodRules rules = new PaymentMethodRules(new PaymentMethodProperties(Map.of(
                PaymentMethod.CARD, new MethodRule(new BigDecimal("300"), Duration.ofSeconds(3)),
                PaymentMethod.BANK_TRANSFER, new MethodRule(new BigDecimal("1000"), Duration.ofSeconds(15)))));
        service = new TransactionService(transactionRepository, merchantService, rules,
                new OperationMapper(JsonMapper.builder().build()));
        merchant = new Merchant();
        merchant.setId(1L);
        merchant.setLogin("m_shop");
    }

    @Test
    @DisplayName("given a new transactionUid over the configured card limit 300, when creating, then LIMIT_EXCEEDED and nothing is written")
    void refusesNewDepositOverLimit() {
        // given
        when(merchantService.getAuthenticatedMerchant()).thenReturn(merchant);
        when(transactionRepository.findByMerchantIdAndTransactionUid(1L, "order-100")).thenReturn(Optional.empty());

        // when, then
        assertThatThrownBy(() -> service.create(depositRequest("300.01")))
                .isInstanceOfSatisfying(ProviderException.class,
                        ex -> assertThat(ex.getErrorCode()).isEqualTo(ErrorCode.LIMIT_EXCEEDED));
        verify(transactionRepository, never()).insertIfAbsent(anyLong(), anyString(), any(), anyString(),
                anyString(), any(), anyString(), any());
    }

    @Test
    @DisplayName("given a stored deposit of 500 and the card limit 300, when the same request comes again, then the stored deposit: the limit applies to a new operation only")
    void answersRepeatOverCurrentLimit() {
        // given
        when(merchantService.getAuthenticatedMerchant()).thenReturn(merchant);
        when(transactionRepository.findByMerchantIdAndTransactionUid(1L, "order-100"))
                .thenReturn(Optional.of(storedTransaction("500.00")));

        // when
        AcceptedOperation<TransactionDto> accepted = service.create(depositRequest("500.00"));

        // then
        assertThat(accepted.created()).isFalse();
        assertThat(accepted.operation().getAmount()).isEqualByComparingTo("500.00");
        verify(transactionRepository, never()).insertIfAbsent(anyLong(), anyString(), any(), anyString(),
                anyString(), any(), anyString(), any());
    }

    @Test
    @DisplayName("given a new transactionUid, when creating, then the exact amount, the method name and the metadata JSON go to the INSERT, and created = true")
    void createsNewDeposit() {
        // given
        when(merchantService.getAuthenticatedMerchant()).thenReturn(merchant);
        when(transactionRepository.insertIfAbsent(eq(1L), eq("order-100"), any(), eq("USD"), eq("CARD"),
                eq("Top up"), eq(URL), anyString())).thenReturn(1);
        when(transactionRepository.findByMerchantIdAndTransactionUid(1L, "order-100"))
                .thenReturn(Optional.empty()).thenReturn(Optional.of(storedTransaction("299.99")));

        // when
        AcceptedOperation<TransactionDto> accepted = service.create(depositRequest("299.99"));

        // then
        assertThat(accepted.created()).isTrue();
        assertThat(accepted.operation().getMerchantId()).isEqualTo("m_shop");
        ArgumentCaptor<BigDecimal> amount = ArgumentCaptor.forClass(BigDecimal.class);
        ArgumentCaptor<String> metadata = ArgumentCaptor.forClass(String.class);
        verify(transactionRepository).insertIfAbsent(anyLong(), anyString(), amount.capture(), anyString(),
                anyString(), anyString(), anyString(), metadata.capture());
        assertThat(amount.getValue()).isEqualByComparingTo("299.99");
        assertThat(metadata.getValue()).isEqualTo("{\"userId\":\"u-1\"}");
    }

    @Test
    @DisplayName("given no metadata, when creating, then NULL goes to the INSERT, not the text \"null\"")
    void passesNullMetadata() {
        // given
        when(merchantService.getAuthenticatedMerchant()).thenReturn(merchant);
        when(transactionRepository.insertIfAbsent(anyLong(), anyString(), any(), anyString(), anyString(), any(),
                anyString(), isNull())).thenReturn(1);
        Transaction stored = storedTransaction("10.00");
        stored.setMetadata(null);
        when(transactionRepository.findByMerchantIdAndTransactionUid(1L, "order-100"))
                .thenReturn(Optional.empty()).thenReturn(Optional.of(stored));

        // when
        AcceptedOperation<TransactionDto> accepted = service.create(depositRequest("10.00").metadata(null));

        // then
        assertThat(accepted.created()).isTrue();
    }

    @Test
    @DisplayName("given the transactionUid exists with the same terms, when creating, then the stored deposit with created = false")
    void returnsStoredDepositOnRepeat() {
        // given
        when(merchantService.getAuthenticatedMerchant()).thenReturn(merchant);
        when(transactionRepository.findByMerchantIdAndTransactionUid(1L, "order-100"))
                .thenReturn(Optional.of(storedTransaction("250.00")));

        // when
        AcceptedOperation<TransactionDto> accepted = service.create(depositRequest("250"));

        // then
        assertThat(accepted.created()).isFalse();
        assertThat(accepted.operation().getAmount()).isEqualByComparingTo("250.00");
    }

    @Test
    @DisplayName("given the transactionUid exists with another description, when creating, then IDEMPOTENCY_CONFLICT")
    void refusesRepeatWithOtherDescription() {
        // given
        when(merchantService.getAuthenticatedMerchant()).thenReturn(merchant);
        when(transactionRepository.findByMerchantIdAndTransactionUid(1L, "order-100"))
                .thenReturn(Optional.of(storedTransaction("250.00")));

        // when, then
        assertThatThrownBy(() -> service.create(depositRequest("250.00").description("other")))
                .isInstanceOfSatisfying(ProviderException.class,
                        ex -> assertThat(ex.getErrorCode()).isEqualTo(ErrorCode.IDEMPOTENCY_CONFLICT))
                .hasMessage("transactionUid order-100 is already used with other data");
    }

    @Test
    @DisplayName("given a deposit of another merchant, when reading it by id, then NOT_FOUND: the query is filtered by the merchant")
    void readsOnlyOwnDeposit() {
        // given
        UUID uid = UUID.randomUUID();
        when(merchantService.getAuthenticatedMerchant()).thenReturn(merchant);
        when(transactionRepository.findByUidAndMerchantId(uid, 1L)).thenReturn(Optional.empty());

        // when, then
        assertThatThrownBy(() -> service.findOwn(uid))
                .isInstanceOfSatisfying(ProviderException.class,
                        ex -> assertThat(ex.getErrorCode()).isEqualTo(ErrorCode.NOT_FOUND));
    }

    @Test
    @DisplayName("given no dates, when listing, then open bounds go to the query instead of NULL, which PostgreSQL cannot type")
    void listsWithOpenBounds() {
        // given
        when(merchantService.getAuthenticatedMerchant()).thenReturn(merchant);
        when(transactionRepository.findPage(eq(1L), any(), any(), any())).thenReturn(List.of());

        // when
        service.findOwnPage(null, null, 0, 20);

        // then
        ArgumentCaptor<Instant> from = ArgumentCaptor.forClass(Instant.class);
        ArgumentCaptor<Instant> to = ArgumentCaptor.forClass(Instant.class);
        ArgumentCaptor<Pageable> page = ArgumentCaptor.forClass(Pageable.class);
        verify(transactionRepository).findPage(eq(1L), from.capture(), to.capture(), page.capture());
        assertThat(from.getValue()).isEqualTo(Instant.EPOCH);
        assertThat(to.getValue()).isEqualTo(Instant.parse("9999-12-31T23:59:59Z"));
        assertThat(page.getValue().getPageSize()).isEqualTo(20);
    }

    @Test
    @DisplayName("given both dates with an offset, when listing, then they go to the query as the same instants")
    void listsWithGivenBounds() {
        // given
        when(merchantService.getAuthenticatedMerchant()).thenReturn(merchant);
        when(transactionRepository.findPage(eq(1L), any(), any(), any())).thenReturn(List.of());

        // when
        service.findOwnPage(OffsetDateTime.parse("2026-11-02T12:00:00+02:00"),
                OffsetDateTime.parse("2026-11-03T10:00:00Z"), 1, 5);

        // then
        verify(transactionRepository).findPage(eq(1L), eq(Instant.parse("2026-11-02T10:00:00Z")),
                eq(Instant.parse("2026-11-03T10:00:00Z")), any());
        verify(transactionRepository, never()).findByUidAndMerchantId(any(), any());
    }

    private static TransactionRequestDto depositRequest(String amount) {
        return new TransactionRequestDto()
                .transactionUid("order-100")
                .amount(new BigDecimal(amount))
                .currency("USD")
                .method(MethodEnum.CARD)
                .description("Top up")
                .notificationUrl(URL)
                .metadata(Map.of("userId", "u-1"));
    }

    private Transaction storedTransaction(String amount) {
        Transaction transaction = new Transaction();
        transaction.setId(5L);
        transaction.setUid(UUID.randomUUID());
        transaction.setMerchant(merchant);
        transaction.setTransactionUid("order-100");
        transaction.setAmount(new BigDecimal(amount));
        transaction.setCurrency("USD");
        transaction.setMethod(PaymentMethod.CARD);
        transaction.setStatus(OperationStatus.PENDING);
        transaction.setDescription("Top up");
        transaction.setNotificationUrl(URL);
        transaction.setMetadata(Map.of("userId", "u-1"));
        transaction.setCreatedAt(Instant.now());
        return transaction;
    }
}
