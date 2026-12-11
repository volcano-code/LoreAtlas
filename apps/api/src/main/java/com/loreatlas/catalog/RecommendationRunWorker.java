package com.loreatlas.catalog;

import static com.loreatlas.catalog.RecommendationRunModels.*;
import jakarta.annotation.PreDestroy;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/** A bounded dispatcher claims from the DB; no remote call runs inside a transaction. */
@Component
public class RecommendationRunWorker {
    private static final Logger LOG=LoggerFactory.getLogger(RecommendationRunWorker.class);
    private final RecommendationRunService runs;
    private final RecommendationStreamClient client;
    private final AgentStartupGate startup;
    private final boolean enabled;
    private final String owner=UUID.randomUUID().toString();
    private final AtomicBoolean closing=new AtomicBoolean();
    private final Semaphore available=new Semaphore(2);
    private final ScheduledExecutorService dispatcher=Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon().name("run-dispatch").factory());
    private final ThreadPoolExecutor workers=new ThreadPoolExecutor(2,2,0,TimeUnit.MILLISECONDS,new ArrayBlockingQueue<>(2),
            Thread.ofPlatform().daemon().name("run-worker-",0).factory(),new ThreadPoolExecutor.AbortPolicy());
    public RecommendationRunWorker(RecommendationRunService runs,RecommendationStreamClient client,AgentStartupGate startup,
                                   @Value("${recommendation-runs.worker-enabled:true}") boolean enabled) {
        this.runs=runs; this.client=client; this.startup=startup; this.enabled=enabled;
    }
    @EventListener(ApplicationReadyEvent.class) public void start() {
        if(enabled) dispatcher.scheduleWithFixedDelay(this::tick,0,200,TimeUnit.MILLISECONDS);
    }
    void tick() {
        if(closing.get()) return;
        try {
            runs.recoverExpired();
            // Recovery remains available while Agent starts. No queued run is claimed or changed yet.
            // Both database transactions have ended before the bounded network probe begins.
            if(!startup.readyToClaim()) return;
            while(!closing.get() && available.tryAcquire()) {
                Claim claim;
                try { claim=runs.claim(owner); }
                catch(RuntimeException e) { available.release(); throw e; }
                if(claim==null) { available.release(); break; }
                if(closing.get()) {
                    try { runs.interruptOwned(owner); runs.release(claim.id(),owner); }
                    finally { available.release(); }
                    break;
                }
                try { workers.execute(()->executeClaim(claim)); }
                catch(RejectedExecutionException e) {
                    try { runs.fail(claim.id(),owner,"RUN_WORKER_UNAVAILABLE","The execution worker could not start this run"); }
                    finally { try { runs.release(claim.id(),owner); } finally { available.release(); } }
                }
            }
        } catch(RuntimeException e) { if(!closing.get()) LOG.warn("Run dispatcher deferred a tick: {}",e.getClass().getSimpleName()); }
    }
    private void executeClaim(Claim claim) {
        try {
            var result=client.execute(claim,trace->{
                if(!runs.trace(claim.id(),owner,trace)) throw new CancellationException("Run is no longer active");
            },()->!closing.get() && runs.running(claim.id(),owner));
            runs.succeed(claim.id(),owner,result);
        } catch(CancellationException ignored) {
            // Cancellation and shutdown state have already been committed by their owner.
        } catch(InterruptedException e) { Thread.currentThread().interrupt(); }
        catch(ApiException e) { runs.fail(claim.id(),owner,e.code(),e.getMessage()); }
        catch(RuntimeException e) { runs.fail(claim.id(),owner,"RUN_WORKER_FAILED","The execution worker failed; create a new run to retry"); }
        finally {
            try { runs.release(claim.id(),owner); }
            catch(RuntimeException e) { LOG.warn("Run claim cleanup deferred until its deadline: {}",e.getClass().getSimpleName()); }
            available.release();
        }
    }
    @PreDestroy void stop() {
        if(!closing.compareAndSet(false,true)) return;
        dispatcher.shutdownNow();
        try { runs.interruptOwned(owner); }
        catch(RuntimeException e) { LOG.warn("Run shutdown persistence deferred until its deadline: {}",e.getClass().getSimpleName()); }
        workers.shutdownNow();
        try { workers.awaitTermination(2,TimeUnit.SECONDS); }
        catch(InterruptedException e) { Thread.currentThread().interrupt(); }
    }
}
