package com.kafka.backend.money;

import com.kafka.backend.common.CurrentUserProvider;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.interfaces.ECPublicKey;
import java.security.spec.X509EncodedKeySpec;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/** Device-key rotation is separate from user authentication and has no ledger privileges. */
@Service
public class MoneyBridgeRenewal {
    private final JdbcTemplate db;
    private final CurrentUserProvider users;
    private final Clock clock;

    @Autowired
    public MoneyBridgeRenewal(JdbcTemplate db, CurrentUserProvider users) {
        this(db, users, Clock.systemUTC());
    }

    MoneyBridgeRenewal(JdbcTemplate db, CurrentUserProvider users, Clock clock) {
        this.db = db;
        this.users = users;
        this.clock = clock;
    }

    public record Bind(UUID installId, String legacyToken, String publicKey) {
        @Override public String toString() { return "BridgeBind[REDACTED]"; }
    }

    public record Renew(UUID deviceId, UUID installId, long generation, UUID requestId,
                        String nextTokenHash, String signature) {
        @Override public String toString() { return "BridgeRenew[REDACTED]"; }
    }

    public record Lease(UUID deviceId, long generation, Instant expiresAt, Instant serverTime) {}

    private record Registration(UUID id, String tokenHash, String key, long generation, UUID requestId,
                                Instant expiresAt, Instant renewalUntil) {}

    private Registration registration(ResultSet row, int ignored) throws SQLException {
        var until = row.getTimestamp("renewal_until");
        return new Registration(row.getObject("id", UUID.class), row.getString("token_hash"),
            row.getString("renewal_public_key"), row.getLong("renewal_generation"),
            row.getObject("renewal_request_id", UUID.class), row.getTimestamp("expires_at").toInstant(),
            until == null ? null : until.toInstant());
    }

    @Transactional
    public Lease bind(Bind input) {
        if (input == null || input.installId() == null || input.legacyToken() == null ||
            !input.legacyToken().matches("mb1_[A-Za-z0-9_-]{43}")) throw denied();
        decodeKey(input.publicKey());
        var found = db.query("""
            select * from money_bridge_devices where user_id=? and install_id=? and token_hash=?
              and revoked_at is null for update
            """, this::registration, users.getCurrentUserId(), input.installId(), MoneyBridgeService.hash(input.legacyToken()));
        if (found.size() != 1) throw denied();
        var device = found.getFirst();
        if (device.key() != null && !device.key().equals(input.publicKey())) throw denied();
        Instant now = clock.instant();
        if (device.key() == null) {
            db.update("update money_bridge_devices set renewal_public_key=?,renewal_until=? where id=?",
                input.publicKey(), Timestamp.from(now.plus(180, ChronoUnit.DAYS)), device.id());
        }
        return new Lease(device.id(), device.generation(), device.expiresAt(), now);
    }

    @Transactional
    public Lease renew(Renew input) {
        if (input == null || input.deviceId() == null || input.installId() == null || input.requestId() == null ||
            input.generation() < 0 || input.nextTokenHash() == null || !input.nextTokenHash().matches("[a-f0-9]{64}")) throw denied();
        var found = db.query("""
            select * from money_bridge_devices where id=? and install_id=? and renewal_public_key is not null
              and revoked_at is null for update
            """, this::registration, input.deviceId(), input.installId());
        if (found.size() != 1) throw denied();
        var device = found.getFirst();
        Instant now = clock.instant();
        if (device.renewalUntil() == null || !device.renewalUntil().isAfter(now) || !validSignature(device.key(), input)) throw denied();
        // Only the immediately preceding request can be acknowledged again after a lost response.
        if (input.requestId().equals(device.requestId()) && input.generation() == device.generation() - 1 &&
            input.nextTokenHash().equals(device.tokenHash())) {
            return new Lease(device.id(), device.generation(), device.expiresAt(), now);
        }
        if (input.generation() != device.generation() || input.nextTokenHash().equals(device.tokenHash()) ||
            input.requestId().equals(device.requestId())) throw denied();
        Instant expiry = now.plus(30, ChronoUnit.DAYS);
        db.update("""
            update money_bridge_devices set token_hash=?,expires_at=?,renewal_generation=renewal_generation+1,
              renewal_request_id=?,renewal_last_at=?,renewal_until=? where id=?
            """, input.nextTokenHash(), Timestamp.from(expiry), input.requestId(), Timestamp.from(now),
            Timestamp.from(now.plus(180, ChronoUnit.DAYS)), device.id());
        return new Lease(device.id(), device.generation() + 1, expiry, now);
    }

    static byte[] signedBytes(Renew v) {
        return String.join("\n", "MONEY-BRIDGE-RENEW-1", v.deviceId().toString(), v.installId().toString(),
            Long.toString(v.generation()), v.requestId().toString(), v.nextTokenHash()).getBytes(StandardCharsets.UTF_8);
    }

    private static PublicKey decodeKey(String key) {
        if (key == null || key.length() > 160 || !key.matches("[A-Za-z0-9_-]+")) throw denied();
        try {
            var parsed = (ECPublicKey) KeyFactory.getInstance("EC").generatePublic(new X509EncodedKeySpec(Base64.getUrlDecoder().decode(key)));
            var parameters = java.security.AlgorithmParameters.getInstance("EC");
            parameters.init(new java.security.spec.ECGenParameterSpec("secp256r1"));
            var expected = parameters.getParameterSpec(java.security.spec.ECParameterSpec.class);
            var actual = parsed.getParams();
            if (!actual.getCurve().equals(expected.getCurve()) || !actual.getGenerator().equals(expected.getGenerator()) ||
                !actual.getOrder().equals(expected.getOrder()) || actual.getCofactor() != expected.getCofactor()) throw denied();
            return parsed;
        } catch (GeneralSecurityException | IllegalArgumentException e) { throw denied(); }
    }

    private static boolean validSignature(String key, Renew value) {
        if (value.signature() == null || value.signature().length() > 120 || !value.signature().matches("[A-Za-z0-9_-]+")) return false;
        try {
            var verify = Signature.getInstance("SHA256withECDSA");
            verify.initVerify(decodeKey(key));
            verify.update(signedBytes(value));
            return verify.verify(Base64.getUrlDecoder().decode(value.signature()));
        } catch (GeneralSecurityException | IllegalArgumentException e) { return false; }
    }

    private static ResponseStatusException denied() {
        return new ResponseStatusException(HttpStatus.FORBIDDEN, "Bridge renewal requires an active device registration");
    }
}
