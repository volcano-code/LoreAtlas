package com.loreatlas.catalog;

import static org.assertj.core.api.Assertions.*;
import static com.loreatlas.catalog.BudgetService.*;

import java.math.BigDecimal;
import java.util.UUID;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;

@SpringBootTest
@ActiveProfiles("test")
@ContextConfiguration(initializers=CatalogueIntegrationTest.DedicatedDatabaseGuard.class)
class UsageLedgerTest {
    @Autowired UsageLedger ledger;
    @Autowired AccountService accounts;
    private final Tariff rates=new Tariff("v1","fixture","test-model","CNY",
            new BigDecimal("1"),new BigDecimal("2"),new BigDecimal("0.50"));
    private static String key(){return UUID.randomUUID().toString();}

    @Test void concurrentReservationsSerializeAndReceiptsNeverDoubleCharge() throws Exception {
        String owner=accounts.register(new AccountModels.Registration("ledger"+key().substring(0,8),key(),"Ledger"),null)
                .session().user().id();
        var limits=new Limits(new BigDecimal("2"),new BigDecimal("1"),new BigDecimal("1"));
        var maximum=new Usage(1000000,0,0);
        var gate=new CountDownLatch(1);
        Callable<String> submit=()->{
            String id=key();
            gate.await();
            try { ledger.reserve(owner,key(),id,rates,"v1",maximum,limits); return id; }
            catch(ApiException e) { assertThat(e.code()).isEqualTo("BUDGET_EXCEEDED"); return ""; }
        };
        try(var pool=Executors.newFixedThreadPool(2)) {
            var first=pool.submit(submit); var second=pool.submit(submit); gate.countDown();
            String a=first.get(), b=second.get();
            assertThat(a.isEmpty()).isNotEqualTo(b.isEmpty());
            var id=a+b;
            assertThat(ledger.entry(id).state()).isEqualTo("held");
            var actual=new Usage(600000,50000,100000);
            var settled=ledger.settle(id,actual);
            assertThat(settled.cost()).isEqualByComparingTo("0.65000000");
            assertThat(ledger.settle(id,actual)).isEqualTo(settled);
            assertThatThrownBy(()->ledger.settle(id,maximum)).isInstanceOf(ApiException.class);
            assertThatThrownBy(()->ledger.reserve(owner,key(),key(),rates,"v0",maximum,limits))
                    .isInstanceOf(ApiException.class).hasMessageContaining("tariff");
            assertThatThrownBy(()->ledger.reserve(owner,key(),key(),rates,"v1",maximum,null))
                    .isInstanceOf(ApiException.class);
        }
    }
}
