package com.loreatlas.catalog;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.stream.Stream;

/** Per-million prices and a fixed 8-place currency ledger. No implicit conversion or free unknown tariff. */
public final class BudgetService {
    private BudgetService() {}
    public record Tariff(String version,String provider,String model,String currency,BigDecimal input,
                         BigDecimal output,BigDecimal cached) {
        public Tariff {
            if (version==null || version.isBlank() || provider==null || provider.isBlank()
                    || model==null || model.isBlank() || currency==null || !currency.matches("[A-Z]{3}")
                    || Stream.of(input,output,cached).anyMatch(n->n==null || n.signum()<0 || n.scale()>8))
                throw ApiException.invalid("Invalid tariff");
        }
    }
    public record Usage(long inputTokens,long outputTokens,long cachedTokens) {
        public Usage {
            if (inputTokens<0 || inputTokens>10_000_000 || outputTokens<0 || outputTokens>65536
                    || cachedTokens<0 || cachedTokens>inputTokens) throw ApiException.invalid("Invalid usage");
        }
    }
    public record Limits(BigDecimal account,BigDecimal daily,BigDecimal job) {}
    public static final Limits LOCAL_ONLY=new Limits(BigDecimal.ZERO,BigDecimal.ZERO,BigDecimal.ZERO);

    public static Tariff local(String model) {
        return new Tariff("local-v1","ollama",model,"CNY",BigDecimal.ZERO,BigDecimal.ZERO,BigDecimal.ZERO);
    }
    public static BigDecimal quote(Tariff tariff,String confirmed,Usage usage) {
        if (tariff==null || !tariff.version.equals(confirmed))
            throw new ApiException(409,"PRICE_CHANGED","Confirm the latest tariff");
        return tariff.input.multiply(BigDecimal.valueOf(usage.inputTokens-usage.cachedTokens))
                .add(tariff.cached.multiply(BigDecimal.valueOf(usage.cachedTokens)))
                .add(tariff.output.multiply(BigDecimal.valueOf(usage.outputTokens)))
                .movePointLeft(6).setScale(8,RoundingMode.CEILING);
    }
}
