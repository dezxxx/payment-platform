package com.dezxxx.webhook.unit.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import com.dezxxx.webhook.exception.ProblemBodyFactory;
import com.dezxxx.webhook.metrics.WebhookMetrics;
import com.dezxxx.webhook.security.SecurityErrorWriter;
import com.dezxxx.webhook.security.SignatureVerifier;
import com.dezxxx.webhook.security.WebhookSignatureFilter;
import io.micrometer.tracing.Tracer;
import java.time.Clock;
import java.time.ZoneOffset;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import tools.jackson.databind.json.JsonMapper;

@ExtendWith(MockitoExtension.class)
@DisplayName("WebhookSignatureFilter: known provider (404), size (413), signature and time (401); only then the controller")
class WebhookSignatureFilterTest {

    private static final String PATH = "/api/v1/webhooks/fake-payment-provider";

    private static final String TIMESTAMP = String.valueOf(SignatureVerifierTest.NOW.getEpochSecond());

    @Mock
    private WebhookMetrics metrics;

    private WebhookSignatureFilter filter;

    private final MockHttpServletResponse response = new MockHttpServletResponse();

    private final MockFilterChain chain = new MockFilterChain();

    @BeforeEach
    void setUp() {
        Clock clock = Clock.fixed(SignatureVerifierTest.NOW, ZoneOffset.UTC);
        filter = new WebhookSignatureFilter(new SignatureVerifier(SignatureVerifierTest.PROPERTIES, clock),
                new SecurityErrorWriter(JsonMapper.builder().build(), new ProblemBodyFactory(Tracer.NOOP, clock)),
                SignatureVerifierTest.PROPERTIES, metrics);
    }

    @Test
    @DisplayName("given a signed body sent now, when filtering, then the chain goes on with the same bytes and nothing is counted")
    void passesSignedBody() throws Exception {
        // given
        MockHttpServletRequest request = webhook(PATH, SignatureVerifierTest.BODY, TIMESTAMP,
                SignatureVerifierTest.providerSignature(TIMESTAMP, SignatureVerifierTest.BODY));

        // when
        filter.doFilter(request, response, chain);

        // then
        assertThat(chain.getRequest()).isNotNull();
        assertThat(chain.getRequest().getInputStream().readAllBytes()).isEqualTo(SignatureVerifierTest.BODY);
        verifyNoInteractions(metrics);
    }

    @Test
    @DisplayName("given a provider name with no settings, when filtering, then 404 PROVIDER_NOT_FOUND, the chain stops, no counter")
    void refusesUnknownProvider() throws Exception {
        // given
        MockHttpServletRequest request = webhook("/api/v1/webhooks/other-bank", SignatureVerifierTest.BODY, TIMESTAMP,
                SignatureVerifierTest.providerSignature(TIMESTAMP, SignatureVerifierTest.BODY));

        // when
        filter.doFilter(request, response, chain);

        // then
        assertThat(response.getStatus()).isEqualTo(404);
        assertThat(response.getContentAsString()).contains("\"error\":\"PROVIDER_NOT_FOUND\"",
                "\"instance\":\"/api/v1/webhooks/other-bank\"");
        assertThat(chain.getRequest()).isNull();
        verifyNoInteractions(metrics);
    }

    @Test
    @DisplayName("given a body over the 64-byte test limit, when filtering, then 413 PAYLOAD_TOO_LARGE and webhook.rejected{cause=size}")
    void refusesLargeBody() throws Exception {
        // given
        byte[] large = new byte[65];
        MockHttpServletRequest request = webhook(PATH, large, TIMESTAMP,
                SignatureVerifierTest.providerSignature(TIMESTAMP, large));

        // when
        filter.doFilter(request, response, chain);

        // then
        assertThat(response.getStatus()).isEqualTo(413);
        assertThat(response.getContentAsString()).contains("\"error\":\"PAYLOAD_TOO_LARGE\"");
        assertThat(chain.getRequest()).isNull();
        verify(metrics).rejected("fake-payment-provider", WebhookMetrics.CAUSE_SIZE);
    }

    @Test
    @DisplayName("given a wrong signature, when filtering, then 401 SIGNATURE_INVALID as problem+json and webhook.rejected{cause=signature}")
    void refusesWrongSignature() throws Exception {
        // given
        MockHttpServletRequest request = webhook(PATH, SignatureVerifierTest.BODY, TIMESTAMP, "0".repeat(64));

        // when
        filter.doFilter(request, response, chain);

        // then
        assertThat(response.getStatus()).isEqualTo(401);
        assertThat(response.getContentType()).isEqualTo("application/problem+json");
        assertThat(response.getContentAsString()).contains("\"error\":\"SIGNATURE_INVALID\"", "\"status\":401");
        assertThat(chain.getRequest()).isNull();
        verify(metrics).rejected("fake-payment-provider", WebhookMetrics.CAUSE_SIGNATURE);
    }

    @Test
    @DisplayName("given a valid signature sent 10 minutes ago, when filtering, then 401 TIMESTAMP_OUT_OF_RANGE and webhook.rejected{cause=timestamp}")
    void refusesOldTimestamp() throws Exception {
        // given
        String old = String.valueOf(SignatureVerifierTest.NOW.minusSeconds(600).getEpochSecond());
        MockHttpServletRequest request = webhook(PATH, SignatureVerifierTest.BODY, old,
                SignatureVerifierTest.providerSignature(old, SignatureVerifierTest.BODY));

        // when
        filter.doFilter(request, response, chain);

        // then
        assertThat(response.getStatus()).isEqualTo(401);
        assertThat(response.getContentAsString()).contains("\"error\":\"TIMESTAMP_OUT_OF_RANGE\"");
        verify(metrics).rejected("fake-payment-provider", WebhookMetrics.CAUSE_TIMESTAMP);
    }

    private static MockHttpServletRequest webhook(String path, byte[] body, String timestamp, String signature) {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", path);
        request.setContentType("application/json");
        request.setContent(body);
        request.addHeader("X-Webhook-Timestamp", timestamp);
        request.addHeader("X-Webhook-Signature", signature);
        return request;
    }
}
