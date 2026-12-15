package com.dezxxx.provider.rest;

import com.dezxxx.provider.api.PayoutsApi;
import com.dezxxx.provider.api.model.PayoutDto;
import com.dezxxx.provider.api.model.PayoutRequestDto;
import com.dezxxx.provider.service.AcceptedOperation;
import com.dezxxx.provider.service.PayoutService;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequiredArgsConstructor
public class PayoutRestControllerV1 implements PayoutsApi {

    private final PayoutService payoutService;

    @Override
    public ResponseEntity<PayoutDto> createPayout(PayoutRequestDto payoutRequestDto) {
        AcceptedOperation<PayoutDto> accepted = payoutService.create(payoutRequestDto);
        return ResponseEntity.status(accepted.created() ? HttpStatus.CREATED : HttpStatus.OK)
                .body(accepted.operation());
    }

    @Override
    public ResponseEntity<PayoutDto> getPayout(UUID uid) {
        return ResponseEntity.ok(payoutService.findOwn(uid));
    }

    @Override
    public ResponseEntity<List<PayoutDto>> getPayouts(OffsetDateTime startDate, OffsetDateTime endDate,
                                                      Integer page, Integer size) {
        return ResponseEntity.ok(payoutService.findOwnPage(startDate, endDate, page, size));
    }
}
