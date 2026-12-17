package com.dezxxx.provider.service;

import com.dezxxx.provider.api.model.TransactionDto;
import com.dezxxx.provider.api.model.TransactionRequestDto;
import com.dezxxx.provider.entity.Merchant;
import com.dezxxx.provider.entity.PaymentMethod;
import com.dezxxx.provider.entity.Transaction;
import com.dezxxx.provider.exception.ErrorCode;
import com.dezxxx.provider.exception.ProviderException;
import com.dezxxx.provider.mapper.OperationMapper;
import com.dezxxx.provider.repository.TransactionRepository;
import com.dezxxx.provider.simulator.PaymentMethodRules;
import com.dezxxx.provider.util.NotificationUrlValidator;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Objects;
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
public class TransactionService {

    private final TransactionRepository transactionRepository;
    private final MerchantService merchantService;
    private final PaymentMethodRules paymentMethodRules;
    private final OperationMapper operationMapper;

    @Transactional
    public AcceptedOperation<TransactionDto> create(TransactionRequestDto request) {
        NotificationUrlValidator.requireValid(request.getNotificationUrl());
        PaymentMethod method = PaymentMethod.valueOf(request.getMethod().name());
        Merchant merchant = merchantService.getAuthenticatedMerchant();

        // a repeat is answered from the stored row: the limit is a rule for a new operation only
        boolean created = findStored(merchant, request).isEmpty() && insertWithinLimit(merchant, method, request);
        Transaction transaction = findStored(merchant, request).orElseThrow();
        if (!created) {
            requireSameRequest(transaction, request);
        }
        log.info("Transaction {} accepted, transactionUid={}, created={}",
                transaction.getUid(), transaction.getTransactionUid(), created);
        return new AcceptedOperation<>(operationMapper.toTransactionDto(transaction), created);
    }

    @Transactional(readOnly = true)
    public TransactionDto findOwn(UUID uid) {
        Merchant merchant = merchantService.getAuthenticatedMerchant();
        return transactionRepository.findByUidAndMerchantId(uid, merchant.getId())
                .map(operationMapper::toTransactionDto)
                .orElseThrow(() -> new ProviderException(ErrorCode.NOT_FOUND, "Transaction not found"));
    }

    @Transactional(readOnly = true)
    public List<TransactionDto> findOwnPage(OffsetDateTime startDate, OffsetDateTime endDate, int page, int size) {
        Merchant merchant = merchantService.getAuthenticatedMerchant();
        CreatedAtRange range = CreatedAtRange.of(startDate, endDate);
        return transactionRepository.findPage(merchant.getId(), range.from(), range.to(), PageRequest.of(page, size))
                .stream()
                .map(operationMapper::toTransactionDto)
                .toList();
    }

    private Optional<Transaction> findStored(Merchant merchant, TransactionRequestDto request) {
        return transactionRepository.findByMerchantIdAndTransactionUid(merchant.getId(), request.getTransactionUid());
    }

    private boolean insertWithinLimit(Merchant merchant, PaymentMethod method, TransactionRequestDto request) {
        paymentMethodRules.checkWithinLimit(method, request.getAmount());
        return insertIfAbsent(merchant, method, request) == 1;
    }

    private int insertIfAbsent(Merchant merchant, PaymentMethod method, TransactionRequestDto request) {
        return transactionRepository.insertIfAbsent(merchant.getId(), request.getTransactionUid(),
                request.getAmount(), request.getCurrency(), method.name(), request.getDescription(),
                request.getNotificationUrl(), operationMapper.metadataToJson(request.getMetadata()));
    }

    private void requireSameRequest(Transaction transaction, TransactionRequestDto request) {
        boolean same = transaction.hasSameTerms(request.getAmount(), request.getCurrency(),
                request.getNotificationUrl(), request.getMetadata())
                && transaction.getMethod().name().equals(request.getMethod().name())
                && Objects.equals(transaction.getDescription(), request.getDescription());
        if (!same) {
            throw ProviderException.idempotencyConflict(request.getTransactionUid());
        }
    }
}
