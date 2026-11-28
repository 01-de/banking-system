package com.banking.transactionservice.client;

import com.banking.transactionservice.config.FeignServiceAuthConfig;
import com.banking.transactionservice.dto.AccountResponse;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestParam;

import java.math.BigDecimal;

@FeignClient(name = "account-service", url = "${account.service.url}", configuration = FeignServiceAuthConfig.class)
public interface AccountServiceClient {
    @PutMapping("/api/v1/accounts/{accountNumber}/deduct")
    String deductBalance(@PathVariable String accountNumber, @RequestParam BigDecimal amount);

    @PutMapping("/api/v1/accounts/{accountNumber}/credit")
    String creditBalance(@PathVariable String accountNumber, @RequestParam BigDecimal amount);

    // Idempotent credit: account-service applies each referenceId at most once, so this is safe to retry.
    @PutMapping("/api/v1/accounts/{accountNumber}/credit")
    String creditBalance(@PathVariable("accountNumber") String accountNumber, @RequestParam("amount") BigDecimal amount,
                         @RequestParam("referenceId") String referenceId);

    @GetMapping("/api/v1/accounts/{accountNumber}")
    AccountResponse getAccount(@PathVariable String accountNumber);

}
