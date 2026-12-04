package com.dezxxx.provider.rest;

import com.dezxxx.provider.api.MerchantsApi;
import com.dezxxx.provider.api.model.MerchantCredentialsDto;
import com.dezxxx.provider.api.model.MerchantRequestDto;
import com.dezxxx.provider.service.MerchantService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequiredArgsConstructor
public class MerchantRestControllerV1 implements MerchantsApi {

    private final MerchantService merchantService;

    @Override
    public ResponseEntity<MerchantCredentialsDto> registerMerchant(MerchantRequestDto merchantRequestDto) {
        return ResponseEntity.status(HttpStatus.CREATED).body(merchantService.register(merchantRequestDto));
    }
}
