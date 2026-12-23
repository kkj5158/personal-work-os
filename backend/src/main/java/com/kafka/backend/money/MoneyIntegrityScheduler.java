package com.kafka.backend.money;

import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name="app.money.integrity-scheduler-enabled",havingValue="true",matchIfMissing=true)
public class MoneyIntegrityScheduler {
    private final MoneyIntegrityService service;

    public MoneyIntegrityScheduler(MoneyIntegrityService service){this.service=service;}

    @Scheduled(fixedDelayString="${app.money.integrity-worker-delay-ms:5000}",initialDelayString="${app.money.integrity-worker-delay-ms:5000}")
    public void queued(){invoke(service::processDue);}

    @Scheduled(cron="${app.money.integrity-incremental-cron:0 */15 * * * *}",zone="Asia/Seoul")
    public void incremental(){invoke(()->service.backfill(false));}

    @Scheduled(cron="${app.money.integrity-daily-cron:0 0 3 * * *}",zone="Asia/Seoul")
    public void daily(){invoke(()->service.backfill(true));}

    private void invoke(Runnable work){
        try{work.run();}
        catch(RuntimeException error){
            LoggerFactory.getLogger(getClass()).warn("Money integrity pass rolled back; work was retained");
        }
    }
}
