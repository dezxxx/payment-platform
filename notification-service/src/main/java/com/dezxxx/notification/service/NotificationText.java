package com.dezxxx.notification.service;

import com.dezxxx.event.TransactionFinalStatus;
import com.dezxxx.event.TransactionType;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

@Getter
@RequiredArgsConstructor
public enum NotificationText {

    REGISTRATION_COMPLETED("Welcome!", "Your registration is complete"),

    DEPOSIT_COMPLETED("Wallet topped up", "Your deposit has been credited to your wallet"),

    DEPOSIT_FAILED("Deposit failed", "Your deposit was not completed, your wallet was not credited"),

    WITHDRAWAL_COMPLETED("Withdrawal completed", "Your withdrawal has been completed"),

    WITHDRAWAL_FAILED("Withdrawal failed", "Your withdrawal was not completed, the money is back in your wallet");

    private final String subject;

    private final String message;

    public static NotificationText ofTransaction(TransactionType type, TransactionFinalStatus status) {
        boolean completed = status == TransactionFinalStatus.COMPLETED;
        return switch (type) {
            case DEPOSIT -> completed ? DEPOSIT_COMPLETED : DEPOSIT_FAILED;
            case WITHDRAWAL -> completed ? WITHDRAWAL_COMPLETED : WITHDRAWAL_FAILED;
        };
    }
}
