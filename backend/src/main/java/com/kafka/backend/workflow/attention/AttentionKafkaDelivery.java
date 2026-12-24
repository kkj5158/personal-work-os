package com.kafka.backend.workflow.attention;

import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Optional delivery channel. Never send prompts, titles, URLs, device IDs or
 * credentials over Kafka. Only the authenticated HTTP transaction writes cards.
 * The consumer records a durable receipt, never reconstructs a card on replay.
 */
@Component
@ConditionalOnProperty(name="wq.kafka.enabled",havingValue="true")
final class AttentionKafkaDelivery {
    private static final Logger log=LoggerFactory.getLogger(AttentionKafkaDelivery.class);
    private final JdbcTemplate db;
    private final String bootstrap, topic, group;
    private final ExecutorService workers=Executors.newFixedThreadPool(2,
        Thread.ofPlatform().daemon().name("wq-delivery-",0).factory());
    private volatile boolean running;

    AttentionKafkaDelivery(JdbcTemplate db, @Value("${wq.kafka.bootstrap}") String bootstrap,
        @Value("${wq.kafka.topic}") String topic, @Value("${wq.kafka.group}") String group) {
        this.db=db;
        this.bootstrap=bootstrap;
        this.topic=topic;
        this.group=group;
    }

    void append(UUID owner,String origin,UUID event) {
        // Called immediately after attention_goal_events INSERT in the same transaction.
        db.update("""
            insert into attention_kafka_delivery(delivery_id,user_id,origin,event_id)
            values(?,?,?,?)
            """,UUID.randomUUID(),owner,origin,event);
    }

    record Notice(UUID id,UUID item,int attempts) {}
    List<Notice> claim() {
        // One autocommitted statement. Serialize each owner's changes, release locks
        // before network I/O, and reclaim published-but-unconsumed notices after 5 min.
        return db.query("""
            with candidate as (
              select d.seq from attention_kafka_delivery d
              where d.consumed_at is null and d.next_attempt <= clock_timestamp()
                and not exists (select 1 from attention_kafka_delivery older
                  where older.user_id=d.user_id and older.consumed_at is null and older.seq<d.seq
                    and older.published_at is null)
              order by d.seq limit 1 for update of d skip locked
            )
            update attention_kafka_delivery d
            set attempts=attempts+1,next_attempt=clock_timestamp()+interval '45 seconds'
            from candidate c, attention_goal_events e
            where d.seq=c.seq and (d.user_id,d.origin,d.event_id)=(e.user_id,e.origin,e.event_id)
            returning d.delivery_id,e.item_id,d.attempts
            """,(r,i)->new Notice(r.getObject(1,UUID.class),r.getObject(2,UUID.class),r.getInt(3)));
    }

    void receive(String key,String value) {
        if(value==null || !value.matches("v1:[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}") ||
           key==null || !key.matches("[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}")) {
            log.warn("Skipped invalid work queue notice");
            return;
        }
        db.update("""
            update attention_kafka_delivery d set consumed_at=clock_timestamp(),
              published_at=coalesce(published_at,clock_timestamp())
            from attention_goal_events e
            where d.delivery_id=? and d.consumed_at is null and e.item_id=?
            and (d.user_id,d.origin,d.event_id)=(e.user_id,e.origin,e.event_id)
            """,UUID.fromString(value.substring(3)),UUID.fromString(key));
    }

    @EventListener(ApplicationReadyEvent.class)
    public synchronized void start() {
        if(running) return;
        running=true;
        workers.execute(()->retryLoop(this::publish));
        workers.execute(()->retryLoop(this::consume));
    }

    @FunctionalInterface interface Job { void run() throws Exception; }
    private void retryLoop(Job job) {
        while(running) {
            try { job.run(); }
            catch(InterruptedException e) { Thread.currentThread().interrupt();return; }
            catch(Exception e) {
                if(!running) return;
                log.warn("Work queue delivery will retry after {}",e.getClass().getSimpleName());
                try { Thread.sleep(5000); }
                catch(InterruptedException i) {Thread.currentThread().interrupt();return;}
            }
        }
    }

    private void publish() throws Exception {
        var configs=Map.<String,Object>of("bootstrap.servers",bootstrap,"acks","all",
            "enable.idempotence",true,"max.block.ms",5000,"delivery.timeout.ms",15000,
            "request.timeout.ms",8000,"client.id","pos-wq-relay");
        var p=new KafkaProducer<String,String>(configs,new StringSerializer(),new StringSerializer());
        try {
            while(running) {
                var notices=claim();
                if(notices.isEmpty()){ Thread.sleep(1200);continue; }
                var event=notices.getFirst();
                p.send(new ProducerRecord<>(topic,event.item().toString(),"v1:"+event.id()))
                    .get(22,TimeUnit.SECONDS);
                db.update("""
                    update attention_kafka_delivery set published_at=coalesce(published_at,clock_timestamp()),
                    next_attempt=clock_timestamp()+interval '5 minutes'
                    where delivery_id=? and attempts=? and consumed_at is null
                    """,event.id(),event.attempts());
            }
        } finally {p.close(Duration.ofSeconds(2));}
    }

    private void consume() {
        var configs=Map.<String,Object>of("bootstrap.servers",bootstrap,"group.id",group,
            "auto.offset.reset","earliest","enable.auto.commit",false,
            "allow.auto.create.topics",false,"max.poll.records",50,"client.id","pos-wq-receipts");
        var c=new KafkaConsumer<String,String>(configs,new StringDeserializer(),new StringDeserializer());
        try {
            c.subscribe(List.of(topic));
            while(running) {
                var records=c.poll(Duration.ofMillis(800));
                if(records.isEmpty())continue;
                for(var record:records) receive(record.key(),record.value());
                c.commitSync(Duration.ofSeconds(8));
            }
        } finally { c.close(Duration.ofSeconds(2)); }
    }

    @PreDestroy
    public void shutdown() {
        running=false;
        workers.shutdownNow();
    }
}
