package com.dezxxx.provider.rest;

import com.dezxxx.provider.api.TransactionsApi;
import com.dezxxx.provider.api.model.TransactionDto;
import com.dezxxx.provider.api.model.TransactionRequestDto;
import com.dezxxx.provider.service.AcceptedOperation;
import com.dezxxx.provider.service.TransactionService;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequiredArgsConstructor
public class TransactionRestControllerV1 implements TransactionsApi {

    private final TransactionService transactionService;

    @Override
    public ResponseEntity<TransactionDto> createTransaction(TransactionRequestDto transactionRequestDto) {
        AcceptedOperation<TransactionDto> accepted = transactionService.create(transactionRequestDto);
        return ResponseEntity.status(accepted.created() ? HttpStatus.CREATED : HttpStatus.OK)
                .body(accepted.operation());
    }

    @Override
    public ResponseEntity<TransactionDto> getTransaction(UUID uid) {
        return ResponseEntity.ok(transactionService.findOwn(uid));
    }

    @Override
    public ResponseEntity<List<TransactionDto>> getTransactions(OffsetDateTime startDate, OffsetDateTime endDate,
                                                                Integer page, Integer size) {
        return ResponseEntity.ok(transactionService.findOwnPage(startDate, endDate, page, size));
    }
}
