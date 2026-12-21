package com.kafka.backend.log;

import com.kafka.backend.common.CurrentUserProvider;
import com.kafka.backend.common.InvalidRequestException;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Base64;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@Service
public class DietThreads {
    private final JdbcTemplate db;
    private final CurrentUserProvider users;
    private final LogService log;
    private final ThreadsGraph graph;
    private final SecureRandom random = new SecureRandom();
    private final String appId;
    private final String appSecret;
    private final String redirect;
    private final SecretKeySpec key;
    private final boolean enabled;

    DietThreads(JdbcTemplate db, CurrentUserProvider users, LogService log, ThreadsGraph graph,
                @Value("${DIET_THREADS_ENABLED:false}") boolean flag,
                @Value("${DIET_THREADS_APP_ID:}") String appId,
                @Value("${DIET_THREADS_APP_SECRET:}") String appSecret,
                @Value("${DIET_THREADS_REDIRECT_URI:}") String redirect,
                @Value("${DIET_THREADS_TOKEN_KEY:}") String encodedKey) {
        this.db = db;
        this.users = users;
        this.log = log;
        this.graph = graph;
        this.appId = appId;
        this.appSecret = appSecret;
        this.redirect = redirect;
        this.key = key(encodedKey);
        this.enabled = flag && appId.matches("[0-9]{1,32}") && !appSecret.isBlank() && safeRedirect(redirect) && key != null;
    }

    private record Account(String id, String username, String ciphertext, Instant expires) {}
    public record Connection(boolean enabled, String accountId, String username, Instant expiresAt, boolean reauthorize) {}
    public record Draft(String accountId, long postRevision, String text, List<UUID> images, boolean confirmed) {}
    public record Publication(String status, String username, Instant publishedAt, String permalink, boolean receiptPending) {}
    private record Delivery(String status, String username, String account, String container, String external,
                            String permalink, Instant published, Instant updated) {
        Publication view() {
            return new Publication(status, username, published, permalink, "PUBLISHED".equals(status) && permalink == null);
        }
    }

    public Connection status() {
        if (!enabled) return new Connection(false, null, null, null, false);
        var account = account(users.getCurrentUserId());
        return account == null ? new Connection(true, null, null, null, false) :
                new Connection(true, account.id(), account.username(), account.expires(), !account.expires().isAfter(Instant.now()));
    }

    public String start() {
        requireEnabled();
        var state = Base64.getUrlEncoder().withoutPadding().encodeToString(random.generateSeed(32));
        db.update("""
            insert into diet_log.threads_oauth_states(owner_id,digest,expires_at) values (?, ?, now()+interval '10 minutes')
            on conflict(owner_id) do update set digest=excluded.digest,expires_at=excluded.expires_at
            """, users.getCurrentUserId(), digest(state));
        return graph.authorization(appId, redirect, state);
    }

    public Connection connect(String state, String code) {
        requireEnabled();
        var owner = users.getCurrentUserId();
        if (state == null || !state.matches("[A-Za-z0-9_-]{43}") || code == null || code.isBlank() || code.length() > 4096 ||
                db.update("delete from diet_log.threads_oauth_states where owner_id=? and digest=? and expires_at>now()",
                        owner, digest(state)) != 1) throw new InvalidRequestException("Threads 연결을 다시 시작하세요.");
        try {
            var token = graph.exchange(appId, appSecret, redirect, code);
            var identity = graph.identity(token.value());
            if (identity.username().length() > 100) throw new ThreadsGraph.Failure();
            db.update("""
                insert into diet_log.threads_accounts(owner_id,account_id,username,token_ciphertext,expires_at)
                values (?,?,?,?,?) on conflict(owner_id) do update set account_id=excluded.account_id,username=excluded.username,
                    token_ciphertext=excluded.token_ciphertext,expires_at=excluded.expires_at
                """, owner, identity.id(), identity.username(), encrypt(owner, token.value()),
                    stamp(Instant.now().plusSeconds(token.lifetime())));
            return status();
        } catch (ThreadsGraph.Failure e) {
            throw unavailable("Threads에서 계정 연결을 완료하지 못했습니다. 앱 권한과 테스트 계정을 확인하세요.");
        }
    }

    public void disconnect() {
        var owner = users.getCurrentUserId();
        log.dietScope().locked(owner, () -> {
            db.update("delete from diet_log.threads_oauth_states where owner_id=?", owner);
            db.update("delete from diet_log.threads_accounts where owner_id=?", owner);
            return null;
        });
    }

    public Publication publication(UUID profile, UUID post) {
        var owner = users.getCurrentUserId();
        var delivery = delivery(owner, profile, post);
        return delivery == null ? new Publication("NONE", null, null, null, false) : delivery.view();
    }

    public Publication prepare(UUID profile, UUID post, Draft draft) {
        requireEnabled();
        var owner = users.getCurrentUserId();
        var account = requireAccount(owner, draft.accountId());
        var text = draft.text() == null ? "" : draft.text().strip();
        var images = draft.images();
        if (!draft.confirmed() || images == null || images.size() > 20 || images.stream().anyMatch(java.util.Objects::isNull)
                || new HashSet<>(images).size() != images.size() || threadsLength(text) > 500
                || (images.isEmpty() && text.isBlank())) throw new InvalidRequestException("공개 확인, 게시 문구 또는 사진을 확인하세요.");
        var diet = log.dietScope();
        var tickets = diet.locked(owner, () -> {
            var existing = delivery(owner, profile, post);
            if (existing != null && !"FAILED".equals(existing.status()) &&
                    !("PREPARING".equals(existing.status()) && existing.updated().isBefore(Instant.now().minusSeconds(300)))) {
                return null;
            }
            var canonical = diet.getPost(profile, post);
            if (!Boolean.TRUE.equals(canonical.get("dietOrigin")))
                throw new InvalidRequestException("이 LOG 기록은 비공개로만 사용할 수 있습니다.");
            if (Boolean.TRUE.equals(canonical.get("archived")) || number(canonical.get("revision")) != draft.postRevision()
                    || !(canonical.get("images") instanceof List<?> attached) || !attached.containsAll(images)) {
                throw new InvalidRequestException("원본 글이 변경되었습니다. 다시 확인하세요.");
            }
            var urls = images.stream().map(id -> {
                var image = diet.image(owner, profile, id);
                String mime = image.get("mime").toString();
                if (!"READY".equals(image.get("state")) || (!"image/jpeg".equals(mime) && !"image/png".equals(mime))
                        || number(image.get("size_bytes")) > 8_000_000) {
                    throw new InvalidRequestException("Threads 사진은 8MB 이하의 JPEG 또는 PNG여야 합니다.");
                }
                var ticket = diet.storage.objects.presignImage(owner, image.get("final_key").toString(), mime);
                if (!"https".equals(ticket.url().getScheme())) throw unavailable("Threads 이미지 저장소에 HTTPS가 필요합니다.");
                return ticket.url().toString();
            }).toList();
            db.update("""
                insert into diet_log.threads_publications(owner_id,profile_id,post_id,account_id,username,text,images,status)
                values (?,?,?,?,?,?,?::uuid[],'PREPARING')
                on conflict(owner_id,profile_id,post_id) do update set account_id=excluded.account_id,username=excluded.username,
                    text=excluded.text,images=excluded.images,status='PREPARING',container_id=null,updated_at=now()
                """, owner, profile, post, account.id(), account.username(), text,
                    "{" + String.join(",", images.stream().map(UUID::toString).toList()) + "}");
            return urls;
        });
        if (tickets == null) return publication(profile, post);
        var reserved = delivery(owner, profile, post);
        try {
            var token = accessToken(owner, account);
            var container = graph.create(token, account.id(), text, tickets);
            markPrepared(owner, profile, post, reserved.updated(), "READY", container);
        } catch (RuntimeException failure) {
            // Container creation alone does not publish. A fresh confirmation can safely retry.
            markPrepared(owner, profile, post, reserved.updated(), "FAILED", null);
        }
        return publication(profile, post);
    }

    public Publication advance(UUID profile, UUID post) {
        requireEnabled();
        var owner = users.getCurrentUserId();
        var pending = delivery(owner, profile, post);
        if (pending == null || pending.container() == null || "FAILED".equals(pending.status())) return publication(profile, post);
        if ("PUBLISHED".equals(pending.status()) && (pending.permalink() != null || pending.external() == null)) return pending.view();
        var account = requireAccount(owner, pending.account());
        try {
            var token = accessToken(owner, account);
            if ("PUBLISHED".equals(pending.status())) return receipt(owner, profile, post, token, pending.external());
            if ("SUBMITTING".equals(pending.status()) && pending.updated().isAfter(Instant.now().minusSeconds(45))) return pending.view();
            var state = graph.status(token, pending.container());
            if ("PUBLISHED".equals(state)) {
                db.update("""
                    update diet_log.threads_publications set status='PUBLISHED',updated_at=now()
                    where owner_id=? and profile_id=? and post_id=? and container_id=?
                    """, owner, profile, post, pending.container());
                return publication(profile, post);
            }
            if (("ERROR".equals(state) || "EXPIRED".equals(state)) && "READY".equals(pending.status())) {
                transition(owner, profile, post, pending, "FAILED");
                return publication(profile, post);
            }
            if (!"READY".equals(pending.status()) || !"FINISHED".equals(state)) return publication(profile, post);
            if (!transition(owner, profile, post, pending, "SUBMITTING")) return publication(profile, post);
            String id;
            try {
                id = graph.publish(token, account.id(), pending.container());
            } catch (RuntimeException failure) {
                db.update("""
                    update diet_log.threads_publications set status='UNCERTAIN',updated_at=now()
                    where owner_id=? and profile_id=? and post_id=? and container_id=? and status='SUBMITTING'
                    """, owner, profile, post, pending.container());
                return publication(profile, post);
            }
            db.update("""
                update diet_log.threads_publications set status='PUBLISHED',external_id=?,published_at=now(),updated_at=now()
                where owner_id=? and profile_id=? and post_id=? and container_id=?
                """, id, owner, profile, post, pending.container());
            return receipt(owner, profile, post, token, id);
        } catch (ThreadsGraph.Failure ex) {
            return publication(profile, post);
        }
    }

    private Publication receipt(UUID owner, UUID profile, UUID post, String token, String id) {
        try {
            var receipt = graph.permalink(token, id);
            db.update("update diet_log.threads_publications set permalink=?,published_at=? where owner_id=? and profile_id=? and post_id=? and external_id=?",
                    receipt.url(), stamp(receipt.timestamp()), owner, profile, post, id);
        } catch (RuntimeException ignored) { /* The acknowledged publish remains recorded. */ }
        return publication(profile, post);
    }

    private boolean transition(UUID owner, UUID profile, UUID post, Delivery prior, String next) {
        return db.update("""
            update diet_log.threads_publications p set status=?,updated_at=now()
            where owner_id=? and profile_id=? and post_id=? and container_id=? and status=?
            and exists(select 1 from diet_log.threads_accounts a where a.owner_id=p.owner_id and a.account_id=p.account_id and a.expires_at>now())
            """, next, owner, profile, post, prior.container(), prior.status()) == 1;
    }

    private void markPrepared(UUID owner, UUID profile, UUID post, Instant reserved, String state, String container) {
        db.update("""
            update diet_log.threads_publications set status=?,container_id=?,updated_at=now()
            where owner_id=? and profile_id=? and post_id=? and status='PREPARING' and updated_at=?
            """, state, container, owner, profile, post, stamp(reserved));
    }

    private Delivery delivery(UUID owner, UUID profile, UUID post) {
        return db.query("""
            select status,username,account_id,container_id,external_id,permalink,published_at,updated_at
              from diet_log.threads_publications where owner_id=? and profile_id=? and post_id=?
            """, (rs,n) -> new Delivery(rs.getString("status"), rs.getString("username"), rs.getString("account_id"),
                rs.getString("container_id"), rs.getString("external_id"), rs.getString("permalink"),
                instant(rs, "published_at"), instant(rs, "updated_at")), owner, profile, post).stream().findFirst().orElse(null);
    }

    private Account account(UUID owner) {
        return db.query("select * from diet_log.threads_accounts where owner_id=?",
                (rs,n)->new Account(rs.getString("account_id"), rs.getString("username"), rs.getString("token_ciphertext"),
                        instant(rs,"expires_at")), owner).stream().findFirst().orElse(null);
    }

    private Account requireAccount(UUID owner, String destination) {
        var account = account(owner);
        if (account == null || !account.id().equals(destination) || !account.expires().isAfter(Instant.now())) {
            throw new InvalidRequestException("확인한 Threads 계정을 다시 연결하세요.");
        }
        return account;
    }

    private String accessToken(UUID owner, Account account) {
        var token = decrypt(owner, account.ciphertext());
        if (account.expires().isAfter(Instant.now().plusSeconds(7 * 86400))) return token;
        var renewed = graph.refresh(token);
        db.update("""
            update diet_log.threads_accounts set token_ciphertext=?,expires_at=? where owner_id=? and account_id=? and token_ciphertext=?
            """, encrypt(owner, renewed.value()), stamp(Instant.now().plusSeconds(renewed.lifetime())), owner, account.id(), account.ciphertext());
        return renewed.value();
    }

    private String encrypt(UUID owner, String token) {
        var iv = new byte[12];
        random.nextBytes(iv);
        var ciphertext = crypt(Cipher.ENCRYPT_MODE, owner, iv, token.getBytes(StandardCharsets.UTF_8));
        return Base64.getEncoder().encodeToString(ByteBuffer.allocate(iv.length+ ciphertext.length).put(iv).put(ciphertext).array());
    }

    private String decrypt(UUID owner, String ciphertext) {
        var data = ByteBuffer.wrap(Base64.getDecoder().decode(ciphertext));
        var iv = new byte[12];
        data.get(iv);
        var bytes = new byte[data.remaining()];
        data.get(bytes);
        return new String(crypt(Cipher.DECRYPT_MODE, owner, iv, bytes), StandardCharsets.UTF_8);
    }

    private byte[] crypt(int mode, UUID owner, byte[] iv, byte[] data) {
        try {
            var cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(mode, key, new GCMParameterSpec(128, iv));
            cipher.updateAAD(owner.toString().getBytes(StandardCharsets.UTF_8));
            return cipher.doFinal(data);
        } catch (GeneralSecurityException e) { throw unavailable("Threads 연결을 다시 설정하세요."); }
    }

    private static SecretKeySpec key(String encoded) {
        try {
            var key = Base64.getDecoder().decode(encoded);
            return key.length == 32 ? new SecretKeySpec(key, "AES") : null;
        } catch (IllegalArgumentException e) { return null; }
    }

    private static boolean safeRedirect(String value) {
        try {
            var uri = URI.create(value);
            return "https".equals(uri.getScheme()) && uri.getHost() != null && "/diet/log".equals(uri.getPath())
                    && uri.getUserInfo() == null && uri.getRawQuery() == null && uri.getFragment() == null;
        } catch (IllegalArgumentException e) { return false; }
    }

    private static String digest(String state) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(state.getBytes(StandardCharsets.UTF_8))); }
        catch (GeneralSecurityException e) { throw new IllegalStateException(e); }
    }

    static int threadsLength(String value) {
        return value.codePoints().map(c -> c > 0xffff ? 4 : c == 0x200d || c == 0xfe0f || (c >= 0x2600 && c <= 0x27ff) ? 3 : 1).sum();
    }
    private static long number(Object value) { return ((Number) value).longValue(); }
    private static Instant instant(ResultSet rs, String name) throws SQLException {
        var time = rs.getObject(name, OffsetDateTime.class);
        return time == null ? null : time.toInstant();
    }
    private static OffsetDateTime stamp(Instant value) { return value.atOffset(java.time.ZoneOffset.UTC); }
    private static ResponseStatusException unavailable(String message) { return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, message); }
    private void requireEnabled() { if (!enabled) throw unavailable("Threads 발행 설정이 비활성입니다."); }
}

@RestController
@RequestMapping("/api/diet/threads")
class DietThreadsController {
    private final DietThreads threads;
    DietThreadsController(DietThreads threads) { this.threads = threads; }

    @GetMapping("/account") DietThreads.Connection account() { return threads.status(); }
    @PostMapping("/authorize") Map<String,String> start() { return Map.of("url", threads.start()); }
    @PostMapping("/callback") DietThreads.Connection callback(@RequestBody Callback input) { return threads.connect(input.state(), input.code()); }
    @PostMapping("/disconnect") @ResponseStatus(HttpStatus.NO_CONTENT) void disconnect() { threads.disconnect(); }
    @GetMapping("/publications/{profile}/{post}") DietThreads.Publication status(@PathVariable UUID profile, @PathVariable UUID post) {
        return threads.publication(profile, post);
    }
    @PostMapping("/publications/{profile}/{post}") DietThreads.Publication prepare(@PathVariable UUID profile, @PathVariable UUID post,
                                                                                     @RequestBody DietThreads.Draft draft) {
        return threads.prepare(profile, post, draft);
    }
    @PostMapping("/publications/{profile}/{post}/advance") DietThreads.Publication advance(@PathVariable UUID profile, @PathVariable UUID post) {
        return threads.advance(profile, post);
    }
    @ExceptionHandler(ResponseStatusException.class)
    org.springframework.http.ResponseEntity<Map<String, String>> problem(ResponseStatusException error) {
        return org.springframework.http.ResponseEntity.status(error.getStatusCode()).body(Map.of("message", error.getReason()));
    }
    record Callback(String state, String code) {}
}
