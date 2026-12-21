package com.loreatlas.catalog;

import jakarta.annotation.PreDestroy;
import java.util.Map;
import java.util.concurrent.*;
import org.slf4j.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

@Component
public class TranslationWorker {
    private static final Logger LOG=LoggerFactory.getLogger(TranslationWorker.class);
    private final TranslationClient client;
    private final TranslationDispatch dispatch;
    private final TranslationRecoveryService recovery;
    private final long delay;
    private final boolean enabled;
    private final ScheduledExecutorService executor=Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("translation-worker").factory());

    public TranslationWorker(TranslationClient client,TranslationDispatch dispatch,TranslationRecoveryService recovery,
            @Value("${LOREATLAS_TRANSLATION_POLL_MS:350}") long delay,
            @Value("${loreatlas.translation.worker-enabled:true}") boolean enabled){
        this.client=client; this.dispatch=dispatch; this.recovery=recovery;
        this.delay=Math.max(1,delay); this.enabled=enabled;
    }
    @EventListener(ApplicationReadyEvent.class)
    public void start(){
        if(client.enabled() && enabled) executor.scheduleWithFixedDelay(this::tick,0,delay,TimeUnit.MILLISECONDS);
    }

    void tick() {
        try {
            recovery.expired();
            var claim=dispatch.claim();
            if(claim==null) return;
            try {
                var work=dispatch.prepare(claim);
                if(work==null) return;
                boolean permitted;
                try {permitted=dispatch.ready(work);}
                catch(ApiException revoked) {permitted=false;}
                var result=permitted ? client.translate(work.batch())
                        : new TranslationClient.Reply(TranslationClient.Outcome.NOT_SENT,null,Map.of());
                dispatch.receive(work,result);
            } catch(ApiException e) { dispatch.interrupted(claim,e.code()); }
            catch(RuntimeException e) {
                LOG.warn("Translation step interrupted: {}",e.getClass().getSimpleName());
                dispatch.interrupted(claim,"WORKER_ERROR");
            }
        } catch(RuntimeException e){LOG.warn("Translation claim deferred: {}",e.getClass().getSimpleName());}
    }

    @PreDestroy void stop(){executor.shutdownNow();}
}
