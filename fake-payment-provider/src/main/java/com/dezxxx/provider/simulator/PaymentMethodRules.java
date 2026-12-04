package com.dezxxx.provider.simulator;

import com.dezxxx.provider.config.PaymentMethodProperties;
import com.dezxxx.provider.config.PaymentMethodProperties.MethodRule;
import com.dezxxx.provider.entity.PaymentMethod;
import com.dezxxx.provider.exception.ErrorCode;
import com.dezxxx.provider.exception.ProviderException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Component;

@Component
@EnableConfigurationProperties(PaymentMethodProperties.class)
public class PaymentMethodRules {

    public static final PaymentMethod PAYOUT_METHOD = PaymentMethod.BANK_TRANSFER;

    private final Map<PaymentMethod, MethodRule> rules;

    public PaymentMethodRules(PaymentMethodProperties properties) {
        this.rules = properties.methods();
        requireRuleForEveryMethod();
    }

    public void checkWithinLimit(PaymentMethod method, BigDecimal amount) {
        BigDecimal limit = rules.get(method).limit();
        if (amount.compareTo(limit) > 0) {
            throw new ProviderException(ErrorCode.LIMIT_EXCEEDED,
                    "Transfer limit for " + method + " is " + limit.setScale(2, RoundingMode.HALF_UP));
        }
    }

    public Duration delayOf(PaymentMethod method) {
        return rules.get(method).delay();
    }

    private void requireRuleForEveryMethod() {
        List<PaymentMethod> missing = Arrays.stream(PaymentMethod.values())
                .filter(method -> !rules.containsKey(method))
                .toList();
        if (!missing.isEmpty()) {
            throw new IllegalStateException("provider.methods has no limit and delay for " + missing);
        }
    }
}
