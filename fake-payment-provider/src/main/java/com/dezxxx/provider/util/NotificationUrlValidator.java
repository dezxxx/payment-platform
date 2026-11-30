package com.dezxxx.provider.util;

import com.dezxxx.provider.exception.ErrorCode;
import com.dezxxx.provider.exception.ProviderException;
import java.net.URI;
import java.net.URISyntaxException;

// the contract's pattern checks only the scheme; an address that does not parse or has no host would break the delivery
public final class NotificationUrlValidator {

    private NotificationUrlValidator() {
    }

    public static void requireValid(String notificationUrl) {
        try {
            if (new URI(notificationUrl).getHost() == null) {
                throw invalid(notificationUrl);
            }
        } catch (URISyntaxException ex) {
            throw invalid(notificationUrl);
        }
    }

    private static ProviderException invalid(String notificationUrl) {
        return new ProviderException(ErrorCode.VALIDATION_ERROR,
                "notificationUrl is not a valid URL: " + notificationUrl);
    }
}
