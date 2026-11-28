package com.banking.accountservice.integration;

import com.banking.accountservice.entity.Account;
import com.banking.accountservice.entity.AccountStatus;
import com.banking.accountservice.entity.AccountType;
import com.banking.accountservice.repository.AccountRepository;
import com.banking.accountservice.service.AccountService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Runs against the real Postgres database (provided by CI) because row locking can't be verified with mocks.
 * Without the SELECT ... FOR UPDATE in AccountService, concurrent read-modify-write cycles lose updates
 * and more deductions succeed than the balance allows.
 */
@SpringBootTest(properties = {
        "spring.kafka.listener.auto-startup=false",
        "spring.kafka.admin.auto-create=false" // CI has no Kafka broker
})
class AccountBalanceConcurrencyTest {

    private static final int THREADS = 20;

    @Autowired
    private AccountService accountService;

    @Autowired
    private AccountRepository accountRepository;

    private String accountNumber;

    @BeforeEach
    void createAccount() {
        accountNumber = String.format("%012d", Math.abs(UUID.randomUUID().getMostSignificantBits()) % 1_000_000_000_000L);
        Account account = new Account();
        account.setUserId("concurrency-test-user");
        account.setAccountHolderName("Concurrency Test");
        account.setAccountNumber(accountNumber);
        account.setEmail("concurrency-" + accountNumber + "@example.com");
        account.setPhone("+10000000000");
        account.setAccountType(AccountType.SAVINGS);
        account.setStatus(AccountStatus.ACTIVE);
        account.setBalance(new BigDecimal("100.00"));
        account.setDailyTransactionLimit(new BigDecimal("100000"));
        accountRepository.save(account);
    }

    @AfterEach
    void deleteAccount() {
        accountRepository.findByAccountNumber(accountNumber).ifPresent(accountRepository::delete);
    }

    @Test
    void concurrentDeductsNeverOverdrawOrLoseUpdates() throws Exception {
        // 20 x 10.00 against a 100.00 balance: exactly 10 must succeed and the balance must land on 0.00
        AtomicInteger succeeded = new AtomicInteger();
        AtomicInteger insufficientFunds = new AtomicInteger();

        runConcurrently(i -> {
            try {
                accountService.deductBalance(accountNumber, new BigDecimal("10.00"));
                succeeded.incrementAndGet();
            } catch (RuntimeException e) {
                if (e.getMessage() != null && e.getMessage().contains("Insufficient funds")) {
                    insufficientFunds.incrementAndGet();
                } else {
                    throw e;
                }
            }
        });

        assertThat(succeeded.get()).isEqualTo(10);
        assertThat(insufficientFunds.get()).isEqualTo(10);
        assertThat(currentBalance()).isEqualByComparingTo("0.00");
    }

    @Test
    void concurrentCreditsAndDeductsAreAllApplied() throws Exception {
        // 10 credits of +5.00 and 10 deducts of -5.00 interleaved: none may be lost, so 100.00 is unchanged
        runConcurrently(i -> {
            if (i % 2 == 0) {
                accountService.creditBalance(accountNumber, new BigDecimal("5.00"));
            } else {
                accountService.deductBalance(accountNumber, new BigDecimal("5.00"));
            }
        });

        assertThat(currentBalance()).isEqualByComparingTo("100.00");
    }

    private BigDecimal currentBalance() {
        return accountRepository.findByAccountNumber(accountNumber).orElseThrow().getBalance();
    }

    private void runConcurrently(java.util.function.IntConsumer task) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(THREADS);
        CountDownLatch startGate = new CountDownLatch(1);
        List<Future<?>> futures = new ArrayList<>();
        try {
            for (int i = 0; i < THREADS; i++) {
                int index = i;
                futures.add(pool.submit(() -> {
                    startGate.await();
                    task.accept(index);
                    return null;
                }));
            }
            startGate.countDown();
            for (Future<?> future : futures) {
                future.get(30, TimeUnit.SECONDS); // rethrows any unexpected failure
            }
        } finally {
            pool.shutdownNow();
        }
    }
}
