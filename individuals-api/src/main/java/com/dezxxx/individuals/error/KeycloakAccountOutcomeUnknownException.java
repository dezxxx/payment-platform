package com.dezxxx.individuals.error;

import java.io.Serial;

// the account may exist
public class KeycloakAccountOutcomeUnknownException extends ApiException {

    @Serial
    private static final long serialVersionUID = 1L;

    public KeycloakAccountOutcomeUnknownException(ErrorCode clientError, Throwable cause) {
        super(clientError, clientError.getDefaultMessage(), cause);
    }
}
