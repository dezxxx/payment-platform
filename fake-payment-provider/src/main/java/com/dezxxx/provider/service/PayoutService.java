package com.dezxxx.provider.service;

import com.dezxxx.provider.api.model.PayoutDto;
import com.dezxxx.provider.api.model.PayoutRequestDto;
import com.dezxxx.provider.entity.Merchant;
import com.dezxxx.provider.entity.Payout;
import com.dezxxx.provider.exception.ErrorCode;
import com.dezxxx.provider.exception.ProviderException;
import com.dezxxx.provider.mapper.OperationMapper;
import com.dezxxx.provider.repository.PayoutRepository;
import com.dezxxx.provider.simulator.PaymentMethodRules;
import com.dezxxx.provider.util.NotificationUrlValidator;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Slf4j
@Service
@RequiredArgsConstructor
public class PayoutService {

    private final PayoutRepository payoutRepository;
    private final MerchantService merchantService;
    private final PaymentMethodRules paymentMethodRules;
    private final OperationMapper operationMapper;

    @Transactional
    public AcceptedOperation<PayoutDto> create(PayoutRequestDto request) {
        NotificationUrlValidator.requireValid(request.getNotificationUrl());
        Merchant merchant = merchantService.getAuthenticatedMerchant();

        // a repeat is answered from the stored row: the limit is a rule for a new operation only
        boolean created = findStored(merchant, request).isEmpty() && insertWithinLimit(merchant, request);
        Payout payout = findStored(merchant, request).orElseThrow();
        if (!created) {
            requireSameRequest(payout, request);
        }
        log.info("Payout {} accepted, transactionUid={}, created={}",
                payout.getUid(), payout.getTransactionUid(), created);
        return new AcceptedOperation<>(operationMapper.toPayoutDto(payout), created);
    }

    @Transactional(readOnly = true)
    public PayoutDto findOwn(UUID uid) {
        Merchant merchant = merchantService.getAuthenticatedMerchant();
        return payoutRepository.findByUidAndMerchantId(uid, merchant.getId())
                .map(operationMapper::toPayoutDto)
                .orElseThrow(() -> new ProviderException(ErrorCode.NOT_FOUND, "Payout not found"));
    }

    @Transactional(readOnly = true)
    public List<PayoutDto> findOwnPage(OffsetDateTime startDate, OffsetDateTime endDate, int page, int size) {
        Merchant merchant = merchantService.getAuthenticatedMerchant();
        CreatedAtRange range = CreatedAtRange.of(startDate, endDate);
        return payoutRepository.findPage(merchant.getId(), range.from(), range.to(), PageRequest.of(page, size))
                .stream()
                .map(operationMapper::toPayoutDto)
                .toList();
    }

    private Optional<Payout> findStored(Merchant merchant, PayoutRequestDto request) {
        return payoutRepository.findByMerchantIdAndTransactionUid(merchant.getId(), request.getTransactionUid());
    }

    private boolean insertWithinLimit(Merchant merchant, PayoutRequestDto request) {
        paymentMethodRules.checkWithinLimit(PaymentMethodRules.PAYOUT_METHOD, request.getAmount());
        return insertIfAbsent(merchant, request) == 1;
    }

    private int insertIfAbsent(Merchant merchant, PayoutRequestDto request) {
        return payoutRepository.insertIfAbsent(merchant.getId(), request.getTransactionUid(), request.getAmount(),
                request.getCurrency(), request.getNotificationUrl(),
                operationMapper.metadataToJson(request.getMetadata()));
    }

    private void requireSameRequest(Payout payout, PayoutRequestDto request) {
        if (!payout.hasSameTerms(request.getAmount(), request.getCurrency(),
                request.getNotificationUrl(), request.getMetadata())) {
            throw ProviderException.idempotencyConflict(request.getTransactionUid());
        }
    }
}
