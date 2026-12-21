package com.loreatlas.catalog;

import static com.loreatlas.catalog.BudgetService.*;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@Transactional
public class UsageLedger {
    private final JdbcTemplate db;
    public UsageLedger(JdbcTemplate db){ this.db=db; }

    public record Entry(String account,String job,String state,Tariff tariff,BigDecimal maximum,
                        Usage usage,BigDecimal cost) {}
    private List<Entry> find(String id) {
        return db.query("""
                SELECT account_id,job_id,state,tariff_version,provider,model,currency,input_rate,output_rate,
                    cache_rate,max_cost,input_tokens,output_tokens,cached_tokens,cost
                FROM usage_ledger WHERE attempt_id=? FOR UPDATE
                """,(rs,n)->new Entry(rs.getString(1),rs.getString(2),rs.getString(3),
                new Tariff(rs.getString(4),rs.getString(5),rs.getString(6),rs.getString(7),
                        rs.getBigDecimal(8),rs.getBigDecimal(9),rs.getBigDecimal(10)),rs.getBigDecimal(11),
                new Usage(rs.getLong(12),rs.getLong(13),rs.getLong(14)),rs.getBigDecimal(15)),id);
    }
    public Entry entry(String id) {
        var rows=find(id);
        if(rows.isEmpty()) throw DocumentLifecycleService.unavailable();
        return rows.getFirst();
    }
    private static ApiException conflict(){
        return new ApiException(409,"RECEIPT_CONFLICT","Attempt already recorded with different details");
    }
    private void check(BigDecimal spent,BigDecimal amount,BigDecimal limit) {
        if(limit==null || spent.add(amount).compareTo(limit)>0)
            throw new ApiException(409,"BUDGET_EXCEEDED","Insufficient budget");
    }

    public Entry reserve(String owner,String job,String id,Tariff rates,String confirmed,Usage bound,Limits limits) {
        var max=quote(rates,confirmed,bound);
        db.queryForObject("SELECT id FROM accounts WHERE id=? FOR UPDATE",String.class,owner);
        var rows=find(id);
        if(!rows.isEmpty()){
            var prior=rows.getFirst();
            if(!prior.account.equals(owner) || !prior.job.equals(job) || !prior.tariff.version().equals(confirmed)
                    || !prior.tariff.model().equals(rates.model()) || !prior.tariff.currency().equals(rates.currency())
                    || !prior.tariff.provider().equals(rates.provider()) || prior.maximum.compareTo(max)!=0)
                throw conflict();
            return prior;
        }
        var day=LocalDate.now(ZoneOffset.UTC);
        if(limits==null) throw ApiException.invalid("A budget is required");
        if(max.signum()!=0) db.query("""
                SELECT COALESCE(SUM(amount),0),COALESCE(SUM(CASE WHEN day_utc=? THEN amount ELSE 0 END),0),
                   COALESCE(SUM(CASE WHEN job_id=? THEN amount ELSE 0 END),0)
                FROM (SELECT job_id, day_utc,CASE WHEN state='held' THEN max_cost ELSE cost END AS amount
                      FROM usage_ledger WHERE account_id=? AND currency=?) totals
                """,rs->{
            rs.next();
            check(rs.getBigDecimal(1),max,limits.account());
            check(rs.getBigDecimal(2),max,limits.daily());
            check(rs.getBigDecimal(3),max,limits.job());
            return true;
        },day,job,owner,rates.currency());
        db.update("""
                INSERT INTO usage_ledger(attempt_id,account_id,job_id,day_utc,state,tariff_version,provider,
                    model,currency,input_rate,output_rate,cache_rate,max_cost) VALUES(?,?,?,?,'held',?,?,?,?,?,?,?,?)
                """,id,owner,job,day,confirmed,rates.provider(),rates.model(),rates.currency(),
                rates.input(),rates.output(),rates.cached(),max);
        return entry(id);
    }
    public Entry settle(String id,Usage usage) {
        var prior=entry(id);
        if (prior.state.equals("settled") && prior.usage.equals(usage)) return prior;
        var cost=quote(prior.tariff,prior.tariff.version(),usage);
        if (!prior.state.equals("held") || cost.compareTo(prior.maximum)>0) throw conflict();
        db.update("""
                UPDATE usage_ledger SET state='settled',cost=?,input_tokens=?,output_tokens=?,cached_tokens=?
                WHERE attempt_id=?
                """,cost,usage.inputTokens(),usage.outputTokens(),usage.cachedTokens(),id);
        return entry(id);
    }
    public void releaseUnsent(String id) {
        if (entry(id).state.equals("settled")) throw conflict();
        db.update("UPDATE usage_ledger SET state='released' WHERE attempt_id=?",id);
    }
}
