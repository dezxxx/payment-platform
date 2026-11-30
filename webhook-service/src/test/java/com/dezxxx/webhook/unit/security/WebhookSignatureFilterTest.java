package com.dezxxx.webhook.unit.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.dezxxx.provider.client.model.TransactionRequestDto;
import com.dezxxx.webhook.config.BankProperties;
import com.dezxxx.webhook.config.WebhookReceiverProperties;
import com.dezxxx.webhook.entity.ProviderWebhook;
import com.dezxxx.webhook.metrics.WebhookMetrics;
import com.dezxxx.webhook.repository.ProviderWebhookRepository;
import com.dezxxx.webhook.security.SecurityErrorWriter;
import com.dezxxx.webhook.security.SignatureVerifier;
import com.dezxxx.webhook.security.WebhookSignatureFilter;
import java.time.Duration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.util.unit.DataSize;
import tools.jackson.databind.json.JsonMapper;

@ExtendWith(MockitoExtension.class)
@DisplayName("WebhookSignatureFilter: every webhook is a row first; only a signed body within the limit reaches the controller")
class WebhookSignatureFilterTest {

    private static final long WEBHOOK_ID = 7L;

    @Mock
    private WebhookMetrics metrics;

    @Mock
    private ProviderWebhookRepository providerWebhookRepository;

    private WebhookSignatureFilter filter;

    private final MockHttpServletResponse response = new MockHttpServletResponse();

    private final MockFilterChain chain = new MockFilterChain();

    @BeforeEach
    void setUp() {
        SignatureVerifier verifier = new SignatureVerifier(new BankProperties("http://bank", "m_shop", "sk",
                SignatureVerifierTest.SECRET, Duration.ofSeconds(2), Duration.ofSeconds(10),
                TransactionRequestDto.MethodEnum.CARD));
        filter = new WebhookSignatureFilter(verifier, new SecurityErrorWriter(JsonMapper.builder().build()),
                new WebhookReceiverProperties(DataSize.ofBytes(64)), metrics, providerWebhookRepository);
    }

    @Test
    @DisplayName("given a signed body, when filtering, then a valid row, the chain goes on with the same bytes and the answer is recorded")
    void passesSignedBody() throws Exception {
        // given
        rowIsSaved();
        MockHttpServletRequest request = webhook(SignatureVerifierTest.BODY, SignatureVerifierTest.SIGNATURE);

        // when
        filter.doFilter(request, response, chain);

        // then
        ProviderWebhook saved = savedRow();
        assertThat(saved.isSignatureValid()).isTrue();
        assertThat(saved.getPath()).isEqualTo("/webhook/transaction");
        assertThat(chain.getRequest()).isNotNull();
        assertThat(chain.getRequest().getAttribute(WebhookSignatureFilter.WEBHOOK_ID)).isEqualTo(WEBHOOK_ID);
        assertThat(chain.getRequest().getInputStream().readAllBytes()).isEqualTo(SignatureVerifierTest.BODY);
        verify(providerWebhookRepository).recordAnswer(WEBHOOK_ID, 200, null);
        verifyNoInteractions(metrics);
    }

    @Test
    @DisplayName("given a wrong signature, when filtering, then a row with signature_valid false, 401 UNAUTHORIZED recorded, the chain stops")
    void refusesWrongSignature() throws Exception {
        // given
        rowIsSaved();
        MockHttpServletRequest request = webhook(SignatureVerifierTest.BODY, "0".repeat(64));

        // when
        filter.doFilter(request, response, chain);

        // then
        assertThat(savedRow().isSignatureValid()).isFalse();
        assertThat(response.getStatus()).isEqualTo(401);
        assertThat(response.getContentAsString()).contains("UNAUTHORIZED");
        assertThat(chain.getRequest()).isNull();
        verify(providerWebhookRepository).recordAnswer(WEBHOOK_ID, 401, "Wrong signature");
        verify(metrics).signatureRejected();
    }

    @Test
    @DisplayName("given a body over the limit, when filtering, then a row without the body and 400 before the signature is computed")
    void refusesTooLargeBody() throws Exception {
        // given
        rowIsSaved();
        MockHttpServletRequest request = webhook(new byte[65], SignatureVerifierTest.SIGNATURE);

        // when
        filter.doFilter(request, response, chain);

        // then
        assertThat(savedRow().getBody()).isNull();
        assertThat(response.getStatus()).isEqualTo(400);
        assertThat(response.getContentAsString()).contains("VALIDATION_ERROR");
        assertThat(chain.getRequest()).isNull();
        verify(providerWebhookRepository).recordAnswer(eq(WEBHOOK_ID), eq(400), any());
        verify(metrics).bodyTooLarge();
    }

    @Test
    @DisplayName("given the database is unavailable, when a signed webhook comes, then 503 SERVICE_UNAVAILABLE and the chain stops: nothing is published without a row")
    void databaseDownAnswers503() throws Exception {
        // given
        when(providerWebhookRepository.save(any())).thenThrow(new DataAccessResourceFailureException("down"));
        MockHttpServletRequest request = webhook(SignatureVerifierTest.BODY, SignatureVerifierTest.SIGNATURE);

        // when
        filter.doFilter(request, response, chain);

        // then
        assertThat(response.getStatus()).isEqualTo(503);
        assertThat(chain.getRequest()).isNull();
        verify(providerWebhookRepository, never()).recordAnswer(anyLong(), anyInt(), any());
    }

    private void rowIsSaved() {
        when(providerWebhookRepository.save(any())).thenAnswer(invocation -> {
            ProviderWebhook webhook = invocation.getArgument(0);
            webhook.setId(WEBHOOK_ID);
            return webhook;
        });
    }

    private ProviderWebhook savedRow() {
        ArgumentCaptor<ProviderWebhook> saved = ArgumentCaptor.forClass(ProviderWebhook.class);
        verify(providerWebhookRepository).save(saved.capture());
        return saved.getValue();
    }

    private static MockHttpServletRequest webhook(byte[] body, String signature) {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/webhook/transaction");
        request.setContent(body);
        request.addHeader("X-Signature", signature);
        return request;
    }
}
