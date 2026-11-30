package com.dezxxx.provider.unit.util;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.dezxxx.provider.exception.ErrorCode;
import com.dezxxx.provider.exception.ProviderException;
import com.dezxxx.provider.util.NotificationUrlValidator;
import org.assertj.core.api.Assertions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@DisplayName("NotificationUrlValidator: the address parses and has a host")
class NotificationUrlValidatorTest {

    @Test
    @DisplayName("given an address with a host and a port, when checking it, then it passes")
    void acceptsAddressWithHost() {
        // when, then
        assertThatCode(() -> NotificationUrlValidator.requireValid("http://webhook-service:8089/webhook/transaction"))
                .doesNotThrowAnyException();
    }

    @ParameterizedTest
    @ValueSource(strings = {"http://[", "http:///webhook/transaction", "http://exa mple.com/hook"})
    @DisplayName("given an address that does not parse or has no host, when checking it, then VALIDATION_ERROR naming it")
    void refusesAddressWithoutHost(String url) {
        // when, then
        assertThatThrownBy(() -> NotificationUrlValidator.requireValid(url))
                .isInstanceOfSatisfying(ProviderException.class,
                        ex -> Assertions.assertThat(ex.getErrorCode()).isEqualTo(ErrorCode.VALIDATION_ERROR))
                .hasMessage("notificationUrl is not a valid URL: " + url);
    }
}
