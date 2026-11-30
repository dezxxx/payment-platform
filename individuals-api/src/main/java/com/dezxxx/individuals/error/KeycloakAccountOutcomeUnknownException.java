package com.dezxxx.individuals.error;

import java.io.Serial;

// the create request was sent and no clear answer came back: Keycloak may hold the account
public class KeycloakAccountOutcomeUnknownException extends ApiException {

    @Serial
    private static final long serialVersionUID = 1L;

    public KeycloakAccountOutcomeUnknownException(ErrorCode clientError, Throwable cause) {
        super(clientError, clientError.getDefaultMessage(), cause);
    }
}
