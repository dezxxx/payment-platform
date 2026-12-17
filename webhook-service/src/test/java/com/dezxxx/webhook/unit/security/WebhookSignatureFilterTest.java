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
@DisplayName("The filter in front of the controller")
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
    @DisplayName("A signed request reaches the controller with the same bytes")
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
    @DisplayName("An unknown provider is rejected with 404 before the controller")
    void refusesUnknownProvider() throws Exception {
        // given
        MockHttpServletRequest request = webhook("/api/v1/webhooks/other-bank", SignatureVerifierTest.BODY, TIMESTAMP,
                SignatureVerifierTest.providerSignature(TIMESTAMP, SignatureVerifierTest.BODY));

        // when
        filter.doFilter(request, response, chain);

        // then
        assertThat(response.getStatus()).isEqualTo(404);
        assertThat(response.getContentAsString()).contains("\"code\":\"PROVIDER_NOT_FOUND\"",
                "\"instance\":\"/api/v1/webhooks/other-bank\"");
        assertThat(chain.getRequest()).isNull();
        verifyNoInteractions(metrics);
    }

    @Test
    @DisplayName("A too large body is rejected with 413 before the controller")
    void refusesLargeBody() throws Exception {
        // given
        byte[] large = new byte[65];
        MockHttpServletRequest request = webhook(PATH, large, TIMESTAMP,
                SignatureVerifierTest.providerSignature(TIMESTAMP, large));

        // when
        filter.doFilter(request, response, chain);

        // then
        assertThat(response.getStatus()).isEqualTo(413);
        assertThat(response.getContentAsString()).contains("\"code\":\"PAYLOAD_TOO_LARGE\"");
        assertThat(chain.getRequest()).isNull();
        verify(metrics).rejected("fake-payment-provider", WebhookMetrics.CAUSE_SIZE);
    }

    @Test
    @DisplayName("A wrong signature is rejected with 401 before the controller")
    void refusesWrongSignature() throws Exception {
        // given
        MockHttpServletRequest request = webhook(PATH, SignatureVerifierTest.BODY, TIMESTAMP, "0".repeat(64));

        // when
        filter.doFilter(request, response, chain);

        // then
        assertThat(response.getStatus()).isEqualTo(401);
        assertThat(response.getContentType()).isEqualTo("application/problem+json");
        assertThat(response.getContentAsString()).contains("\"code\":\"SIGNATURE_INVALID\"", "\"status\":401");
        assertThat(chain.getRequest()).isNull();
        verify(metrics).rejected("fake-payment-provider", WebhookMetrics.CAUSE_SIGNATURE);
    }

    @Test
    @DisplayName("An old notification is rejected with 401 before the controller")
    void refusesOldTimestamp() throws Exception {
        // given
        String old = String.valueOf(SignatureVerifierTest.NOW.minusSeconds(600).getEpochSecond());
        MockHttpServletRequest request = webhook(PATH, SignatureVerifierTest.BODY, old,
                SignatureVerifierTest.providerSignature(old, SignatureVerifierTest.BODY));

        // when
        filter.doFilter(request, response, chain);

        // then
        assertThat(response.getStatus()).isEqualTo(401);
        assertThat(response.getContentAsString()).contains("\"code\":\"TIMESTAMP_OUT_OF_RANGE\"");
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
