package com.kafka.backend.money;

import com.kafka.backend.common.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.server.ResponseStatusException;
import java.util.*;
import java.time.*;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.security.spec.ECGenParameterSpec;
import static org.assertj.core.api.Assertions.*;

@EnabledIfEnvironmentVariable(named="DEV_DB_URL",matches=".+")
class MoneyBridgePostgresTest {
    interface Check{void run(MoneyBridgeService b,JdbcTemplate db);}
    void rollback(Check check)throws Exception{try(var c=MoneyPostgresIntegrationTest.connection()){c.setAutoCommit(false);try{var db=new JdbcTemplate(new SingleConnectionDataSource(c,true));check.run(new MoneyBridgeService(db,()->MoneyPostgresIntegrationTest.OWNER),db);}finally{SecurityContextHolder.clearContext();c.rollback();}}}
    @Test void enrollmentIsSingleUseHashedExpiringAndRotationRevokesOldCredential()throws Exception{rollback((b,db)->{
        var code=b.enroll();UUID install=UUID.randomUUID();var credential=b.exchange(code.code(),install);
        assertThat(b.authenticate(credential.token()).ownerId()).isEqualTo(MoneyPostgresIntegrationTest.OWNER);
        assertThatThrownBy(()->b.exchange(code.code(),install)).isInstanceOf(ResponseStatusException.class);
        assertThat(credential.toString()).doesNotContain(credential.token());
        assertThat(db.queryForObject("select token_hash from money_bridge_devices where install_id=?",String.class,install)).isEqualTo(MoneyBridgeService.hash(credential.token()));
        var rotated=b.exchange(b.enroll().code(),install);assertThatThrownBy(()->b.authenticate(credential.token())).isInstanceOf(ResponseStatusException.class);
        assertThat(b.authenticate(rotated.token()).installId()).isEqualTo(install);
        db.update("update money_bridge_devices set expires_at=now()-interval '1 second' where install_id=?",install);
        assertThatThrownBy(()->b.authenticate(rotated.token())).isInstanceOf(ResponseStatusException.class);
        var expired=b.enroll();db.update("update money_bridge_enrollments set expires_at=now()-interval '1 second' where code_hash=?",MoneyBridgeService.hash(expired.code()));
        assertThatThrownBy(()->b.exchange(expired.code(),install)).isInstanceOf(ResponseStatusException.class);
    });}
    @Test void ownerIsolationRevocationAndCanonicalIdempotency()throws Exception{rollback((b,db)->{
        var c=b.exchange(b.enroll().code(),UUID.randomUUID());var auth=b.authenticate(c.token());
        var stranger=new MoneyBridgeService(db,UUID::randomUUID);
        assertThat(stranger.devices()).isEmpty();assertThatThrownBy(()->stranger.revoke(auth.deviceId())).isInstanceOf(ResponseStatusException.class);
        SecurityContextHolder.getContext().setAuthentication(auth);
        var money=MoneyPostgresIntegrationTest.service(db,auth.ownerId());
        Map<String,Object> body=new HashMap<>(Map.of("deviceId",auth.installId().toString(),"idempotencyKey","money-bridge:"+UUID.randomUUID(),"sourcePackage","com.kakaobank.channel","postedAt","2026-09-26T00:00:00Z","text","SYNTHETIC BRIDGE DIAGNOSTIC — not a financial transaction"));
        var first=money.ingest(body);assertThat(first.created()).isTrue();var second=money.ingest(body);assertThat(second.created()).isFalse();assertThat(second.notification().id()).isEqualTo(first.notification().id());
        b.receipt(auth,201);b.receipt(auth,200);assertThat(b.devices().stream().filter(d->d.id().equals(auth.deviceId())).findFirst().orElseThrow().duplicateCount()).isEqualTo(1);
        body.put("deviceId",UUID.randomUUID().toString());assertThatThrownBy(()->money.ingest(body)).isInstanceOf(InvalidRequestException.class);
        body.put("deviceId",auth.installId().toString());body.put("sourcePackage","com.example.unlisted");assertThatThrownBy(()->money.ingest(body)).isInstanceOf(InvalidRequestException.class);
        b.revoke(auth.deviceId());assertThatThrownBy(()->b.authenticate(c.token())).isInstanceOf(ResponseStatusException.class);
    });}

    @Test void deviceKeyRenewsForNinetySixDaysAndReplaysOnlyTheLastRequest() throws Exception {
        var keys = KeyPairGenerator.getInstance("EC");
        keys.initialize(new ECGenParameterSpec("secp256r1"));
        var key = keys.generateKeyPair();
        var base64 = Base64.getUrlEncoder().withoutPadding();
        rollback((bridge, db) -> {
            UUID install = UUID.randomUUID();
            var legacy = bridge.exchange(bridge.enroll().code(), install);
            var start = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MICROS);
            var bind = new MoneyBridgeRenewal.Bind(install, legacy.token(), base64.encodeToString(key.getPublic().getEncoded()));
            var stranger = new MoneyBridgeRenewal(db, UUID::randomUUID, Clock.fixed(start, ZoneOffset.UTC));
            assertThatThrownBy(() -> stranger.bind(bind)).isInstanceOf(ResponseStatusException.class);
            var service = new MoneyBridgeRenewal(db, () -> legacy.ownerId(), Clock.fixed(start, ZoneOffset.UTC));
            var registration = service.bind(bind);
            UUID device = registration.deviceId();
            MoneyBridgeRenewal.Renew previous = null;
            for (int n = 1; n <= 4; n++) {
                Instant checkAt = start.plus(Duration.ofDays(n * 24L));
                var clocked = new MoneyBridgeRenewal(db, () -> legacy.ownerId(), Clock.fixed(checkAt, ZoneOffset.UTC));
                String token = "mb1_" + base64.encodeToString(new java.security.SecureRandom().generateSeed(32));
                var unsigned = new MoneyBridgeRenewal.Renew(device, install, n - 1, UUID.randomUUID(), MoneyBridgeService.hash(token), "");
                MoneyBridgeRenewal.Renew request;
                try {
                    var signer = Signature.getInstance("SHA256withECDSA");
                    signer.initSign(key.getPrivate());
                    signer.update(MoneyBridgeRenewal.signedBytes(unsigned));
                    request = new MoneyBridgeRenewal.Renew(device, install, n - 1, unsigned.requestId(),
                        unsigned.nextTokenHash(), base64.encodeToString(signer.sign()));
                } catch (Exception error) { throw new AssertionError(error); }
                assertThat(clocked.renew(request).generation()).isEqualTo(n);
                assertThat(clocked.renew(request).expiresAt()).isEqualTo(checkAt.plus(Duration.ofDays(30)));
                assertThat(bridge.authenticate(token).installId()).isEqualTo(install);
                var stale = previous;
                if (stale != null) assertThatThrownBy(() -> clocked.renew(stale)).isInstanceOf(ResponseStatusException.class);
                previous = request;
            }
            bridge.revoke(device);
            var last = previous;
            assertThatThrownBy(() -> service.renew(last)).isInstanceOf(ResponseStatusException.class);
            // A previous API build changes only the legacy fields when exchanging a new code.
            db.update("update money_bridge_devices set token_hash=?,expires_at=now()+interval '30 days',revoked_at=null where id=?",
                MoneyBridgeService.hash("legacy-rollback-fixture"), device);
            assertThatThrownBy(() -> service.renew(last)).isInstanceOf(ResponseStatusException.class);
            assertThat(db.queryForObject("select renewal_public_key from money_bridge_devices where id=?",String.class,device)).isNull();
        });
    }
}
