package com.loreatlas.catalog;

import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.time.Duration;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/** Each connection has a bounded lifetime and executor slot. Authentication is checked on every delivery. */
@Component
public class RecommendationRunStreams {
    private final RecommendationRunService runs;
    private final AccountService accounts;
    private final ThreadPoolExecutor readers=new ThreadPoolExecutor(0,16,30,TimeUnit.SECONDS,new SynchronousQueue<>(),
            Thread.ofPlatform().daemon().name("run-stream-",0).factory(),new ThreadPoolExecutor.AbortPolicy());
    private final ScheduledThreadPoolExecutor deadlines=new ScheduledThreadPoolExecutor(1,Thread.ofPlatform().daemon().name("run-stream-deadline").factory());
    public RecommendationRunStreams(RecommendationRunService runs,AccountService accounts) {
        this.runs=runs; this.accounts=accounts; deadlines.setRemoveOnCancelPolicy(true);
    }

    SseEmitter subscribe(String accountId,String token,String id,int after) {
        // Authorization and cursor validation occur before any streaming response headers are committed.
        runs.events(accountId,id,after);
        SseEmitter emitter=new SseEmitter(20_000L);
        AtomicBoolean done=new AtomicBoolean();
        var pending=new FutureTask<Void>(()->{ consume(emitter,done,accountId,token,id,after); return null; });
        Runnable finish=()->{ if(done.compareAndSet(false,true)) pending.cancel(true); };
        emitter.onCompletion(finish); emitter.onTimeout(finish); emitter.onError(error->finish.run());
        try { readers.execute(pending); }
        catch(RejectedExecutionException e) { throw new ApiException(503,"RUN_STREAM_LIMIT","Too many active progress subscriptions; retry shortly"); }
        // complete() shares the emitter write lock. A stalled socket must not block this
        // one scheduler and postpone every other connection's cancellation deadline.
        // The reader finally block completes its emitter after send unwinds; the servlet
        // container also enforces the emitter's own asynchronous timeout.
        ScheduledFuture<?> expiry=deadlines.schedule(finish,20,TimeUnit.SECONDS);
        emitter.onCompletion(()->expiry.cancel(false));
        return emitter;
    }
    private void consume(SseEmitter emitter,AtomicBoolean done,String accountId,String token,String id,int after) {
        int cursor=after; long started=System.nanoTime(), heartbeat=started;
        try {
            if(!valid(accountId,token)) return;
            emitter.send(SseEmitter.event().reconnectTime(1000).comment("connected"));
            while(!done.get() && System.nanoTime()-started<Duration.ofSeconds(20).toNanos()) {
                if(!valid(accountId,token)) return;
                var batch=runs.events(accountId,id,cursor);
                for(var event:batch.items()) {
                    if(done.get() || !valid(accountId,token)) return;
                    emitter.send(SseEmitter.event().id(Integer.toString(event.sequence())).name("run").data(event,MediaType.APPLICATION_JSON));
                    cursor=event.sequence();
                    if("terminal".equals(event.type())) return;
                }
                if(RecommendationRunService.TERMINAL.contains(batch.status()) && cursor>=batch.lastSequence()) return;
                long now=System.nanoTime();
                if(now-heartbeat>=Duration.ofSeconds(3).toNanos()) {
                    if(!valid(accountId,token)) return;
                    emitter.send(SseEmitter.event().comment("heartbeat")); heartbeat=now;
                }
                Thread.sleep(100);
            }
        } catch(InterruptedException e) { Thread.currentThread().interrupt(); }
        catch(IOException | RuntimeException ignored) {
            // Client disconnects, deleted records and expired sessions terminate only this subscription.
        } finally { done.set(true); emitter.complete(); }
    }
    private boolean valid(String accountId,String token) {
        var session=accounts.resolve(token); return session!=null && accountId.equals(session.user().id());
    }
    @PreDestroy void close() { readers.shutdownNow(); deadlines.shutdownNow(); }
}
