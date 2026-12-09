package com.dezxxx.payment.repository;

import com.dezxxx.payment.entity.PaymentMethod;
import com.dezxxx.payment.entity.PaymentMethodRule;
import java.util.List;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

// both tables of the catalogue: a method is never read without its rules
public interface PaymentMethodRepository extends JpaRepository<PaymentMethod, UUID> {

    // the rule of this country and the rule of every country both come back; the service takes the country one.
    // The payment creation uses it too and picks its method from the list: the catalogue is a few rows
    @Query("select r from PaymentMethodRule r join fetch r.paymentMethod m"
            + " where m.active = true and r.currencyCode = :currencyCode"
            + " and (r.countryAlpha3 = :countryAlpha3 or r.countryAlpha3 is null)"
            + " order by m.code")
    List<PaymentMethodRule> findRulesOfActiveMethods(String currencyCode, String countryAlpha3);
}
