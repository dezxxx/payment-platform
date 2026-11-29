package com.dezxxx.webhook.unit.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import com.dezxxx.provider.client.model.TransactionRequestDto;
import com.dezxxx.webhook.config.BankProperties;
import com.dezxxx.webhook.config.WebhookReceiverProperties;
import com.dezxxx.webhook.metrics.WebhookMetrics;
import com.dezxxx.webhook.security.SecurityErrorWriter;
import com.dezxxx.webhook.security.SignatureVerifier;
import com.dezxxx.webhook.security.WebhookSignatureFilter;
import java.time.Duration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.util.unit.DataSize;
import tools.jackson.databind.json.JsonMapper;

@ExtendWith(MockitoExtension.class)
@DisplayName("WebhookSignatureFilter: only a signed body within the limit reaches the controller")
class WebhookSignatureFilterTest {

    @Mock
    private WebhookMetrics metrics;

    private WebhookSignatureFilter filter;

    private final MockHttpServletResponse response = new MockHttpServletResponse();

    private final MockFilterChain chain = new MockFilterChain();

    @BeforeEach
    void setUp() {
        SignatureVerifier verifier = new SignatureVerifier(new BankProperties("http://bank", "m_shop", "sk",
                SignatureVerifierTest.SECRET, Duration.ofSeconds(2), Duration.ofSeconds(10),
                TransactionRequestDto.MethodEnum.CARD));
        filter = new WebhookSignatureFilter(verifier, new SecurityErrorWriter(JsonMapper.builder().build()),
                new WebhookReceiverProperties(DataSize.ofBytes(64)), metrics);
    }

    @Test
    @DisplayName("given a signed body, when filtering, then the chain goes on and the controller can read the same bytes again")
    void passesSignedBody() throws Exception {
        // given
        MockHttpServletRequest request = webhook(SignatureVerifierTest.BODY, SignatureVerifierTest.SIGNATURE);

        // when
        filter.doFilter(request, response, chain);

        // then
        assertThat(chain.getRequest()).isNotNull();
        assertThat(chain.getRequest().getInputStream().readAllBytes()).isEqualTo(SignatureVerifierTest.BODY);
        assertThat(response.getStatus()).isEqualTo(200);
        verifyNoInteractions(metrics);
    }

    @Test
    @DisplayName("given a wrong signature, when filtering, then 401 UNAUTHORIZED, the chain stops and the rejection is counted")
    void refusesWrongSignature() throws Exception {
        // given
        MockHttpServletRequest request = webhook(SignatureVerifierTest.BODY, "0".repeat(64));

        // when
        filter.doFilter(request, response, chain);

        // then
        assertThat(response.getStatus()).isEqualTo(401);
        assertThat(response.getContentAsString()).contains("UNAUTHORIZED");
        assertThat(chain.getRequest()).isNull();
        verify(metrics).signatureRejected();
    }

    @Test
    @DisplayName("given a body over the limit, when filtering, then 400 before the signature is computed")
    void refusesTooLargeBody() throws Exception {
        // given
        MockHttpServletRequest request = webhook(new byte[65], SignatureVerifierTest.SIGNATURE);

        // when
        filter.doFilter(request, response, chain);

        // then
        assertThat(response.getStatus()).isEqualTo(400);
        assertThat(response.getContentAsString()).contains("VALIDATION_ERROR");
        assertThat(chain.getRequest()).isNull();
        verify(metrics).bodyTooLarge();
    }

    private static MockHttpServletRequest webhook(byte[] body, String signature) {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/webhook/transaction");
        request.setContent(body);
        request.addHeader("X-Signature", signature);
        return request;
    }
}
