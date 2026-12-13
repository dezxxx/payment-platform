package com.dezxxx.transaction.integration;

import static org.assertj.core.api.Assertions.assertThat;

import com.dezxxx.transaction.api.model.TransactionConfirmResponseDto;
import com.dezxxx.transaction.integration.support.IntegrationTest;
import java.math.BigDecimal;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("individuals-api → transaction-service: the provider's id kept with a deposit or a withdrawal, once")
class ProviderPaymentIT extends IntegrationTest {

    private static final BigDecimal AMOUNT = new BigDecimal("100.00");

    @Test
    @DisplayName("given a PENDING deposit, when its provider id is set, then 200 with both ids, the column filled and the status untouched")
    void keepsProviderPaymentId() {
        // given
        UUID user = UUID.randomUUID();
        TransactionConfirmResponseDto deposit = confirmed(user, createWallet(user), AMOUNT);
        UUID providerPaymentId = UUID.randomUUID();

        // when, then
        providerPayment(user, deposit.getTransactionId(), providerPaymentId)
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.transactionId").isEqualTo(deposit.getTransactionId().toString())
                .jsonPath("$.providerPaymentId").isEqualTo(providerPaymentId.toString());
        assertThat(storedProviderPaymentId(deposit.getTransactionId(), user)).isEqualTo(providerPaymentId);
        assertThat(storedStatus(deposit.getTransactionId(), user)).isEqualTo("PENDING");
    }

    @Test
    @DisplayName("given the provider id kept already, when the same id comes again, then 200: a repeat changes nothing")
    void sameIdAgainIsRepeat() {
        // given
        UUID user = UUID.randomUUID();
        TransactionConfirmResponseDto deposit = confirmed(user, createWallet(user), AMOUNT);
        UUID providerPaymentId = UUID.randomUUID();
        providerPayment(user, deposit.getTransactionId(), providerPaymentId).expectStatus().isOk();

        // when, then
        providerPayment(user, deposit.getTransactionId(), providerPaymentId).expectStatus().isOk();
        assertThat(storedProviderPaymentId(deposit.getTransactionId(), user)).isEqualTo(providerPaymentId);
    }

    @Test
    @DisplayName("given the provider id kept already, when another id comes, then 409 PROVIDER_PAYMENT_MISMATCH, the stored id stays and the mismatch is counted")
    void otherIdIsMismatch() {
        // given
        UUID user = UUID.randomUUID();
        UUID wallet = createWallet(user);
        fund(wallet, user, new BigDecimal("500.00"));
        TransactionConfirmResponseDto withdrawal = confirmedWithdrawal(user, wallet, AMOUNT);
        UUID stored = UUID.randomUUID();
        providerPayment(user, withdrawal.getTransactionId(), stored).expectStatus().isOk();
        double mismatchesBefore = mismatches("WITHDRAWAL");

        // when, then
        providerPayment(user, withdrawal.getTransactionId(), UUID.randomUUID())
                .expectStatus().isEqualTo(409)
                .expectBody()
                .jsonPath("$.error").isEqualTo("PROVIDER_PAYMENT_MISMATCH");
        assertThat(storedProviderPaymentId(withdrawal.getTransactionId(), user)).isEqualTo(stored);
        assertThat(mismatches("WITHDRAWAL")).isEqualTo(mismatchesBefore + 1);
    }

    @Test
    @DisplayName("given another user's deposit, when its provider id is set, then 404 TRANSACTION_NOT_FOUND and nothing written")
    void foreignTransactionNotFound() {
        // given
        UUID owner = UUID.randomUUID();
        TransactionConfirmResponseDto deposit = confirmed(owner, createWallet(owner), AMOUNT);

        // when, then
        providerPayment(UUID.randomUUID(), deposit.getTransactionId(), UUID.randomUUID())
                .expectStatus().isNotFound()
                .expectBody()
                .jsonPath("$.error").isEqualTo("TRANSACTION_NOT_FOUND");
        assertThat(storedProviderPaymentId(deposit.getTransactionId(), owner)).isNull();
    }

    @Test
    @DisplayName("given a transfer, when a provider id is set for it, then 404 TRANSACTION_NOT_FOUND: a transfer never reaches the provider")
    void transferNotFound() {
        // given
        UUID user = UUID.randomUUID();
        UUID source = createWallet(user);
        UUID target = createWallet(user);
        fund(source, user, new BigDecimal("500.00"));
        TransactionConfirmResponseDto transfer = confirmedTransfer(user, source, target, AMOUNT);

        // when, then
        providerPayment(user, transfer.getTransactionId(), UUID.randomUUID()).expectStatus().isNotFound();
    }

    @Test
    @DisplayName("given a body without providerPaymentId, when it is sent, then 400 VALIDATION_ERROR")
    void missingIdIsValidationError() {
        // given
        UUID user = UUID.randomUUID();
        TransactionConfirmResponseDto deposit = confirmed(user, createWallet(user), AMOUNT);

        // when, then
        post(user, "/api/v1/transactions/" + deposit.getTransactionId() + "/provider-payment", "{}")
                .expectStatus().isBadRequest()
                .expectBody()
                .jsonPath("$.error").isEqualTo("VALIDATION_ERROR");
    }

    private double mismatches(String type) {
        return meterRegistry.get("transaction.provider.payment.mismatch").tag("type", type).counter().count();
    }
}
