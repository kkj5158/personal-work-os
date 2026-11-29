package com.kafka.backend.log;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Component
class ThreadsGraph {
    private static final String GRAPH = "https://graph.threads.com";
    private final ObjectMapper json;
    private final HttpClient client;

    @org.springframework.beans.factory.annotation.Autowired
    ThreadsGraph(ObjectMapper json) {
        this(json, HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(6))
                .followRedirects(HttpClient.Redirect.NEVER).build());
    }

    ThreadsGraph(ObjectMapper json, HttpClient client) { this.json = json; this.client = client; }

    record Token(String value, long lifetime) {}
    record Identity(String id, String username) {}
    record Permalink(String url, java.time.Instant timestamp) {}

    String authorization(String appId, String redirect, String state) {
        return "https://www.threads.com/oauth/authorize?" + form(Map.of("client_id", appId, "redirect_uri", redirect,
                "scope", "threads_basic,threads_content_publish", "response_type", "code", "state", state));
    }

    Token exchange(String appId, String secret, String redirect, String code) {
        var shortToken = required(call("POST", "/oauth/access_token", null, Map.of("client_id", appId,
                "client_secret", secret, "redirect_uri", redirect, "code", code,
                "grant_type", "authorization_code")), "access_token");
        return token(call("GET", "/access_token", shortToken, Map.of("client_secret", secret,
                "grant_type", "th_exchange_token", "access_token", shortToken)));
    }

    Token refresh(String token) {
        return token(call("GET", "/refresh_access_token", token,
                Map.of("grant_type", "th_refresh_token", "access_token", token)));
    }

    Identity identity(String token) {
        var node = call("GET", "/v1.0/me", token, Map.of("fields", "id,username"));
        return new Identity(id(node), required(node, "username"));
    }

    String create(String token, String account, String text, List<String> imageUrls) {
        var post = new HashMap<String, String>();
        if (!text.isBlank()) post.put("text", text);
        if (imageUrls.isEmpty()) {
            post.put("media_type", "TEXT");
        } else if (imageUrls.size() == 1) {
            post.put("media_type", "IMAGE");
            post.put("image_url", imageUrls.getFirst());
        } else {
            var children = new ArrayList<String>();
            for (String url : imageUrls) {
                children.add(id(call("POST", "/v1.0/" + account + "/threads", token,
                        Map.of("media_type", "IMAGE", "image_url", url, "is_carousel_item", "true"))));
            }
            post.put("media_type", "CAROUSEL");
            post.put("children", String.join(",", children));
        }
        return id(call("POST", "/v1.0/" + account + "/threads", token, post));
    }

    String status(String token, String container) {
        return required(call("GET", "/v1.0/" + container, token, Map.of("fields", "status")), "status");
    }

    String publish(String token, String account, String container) {
        return id(call("POST", "/v1.0/" + account + "/threads_publish", token, Map.of("creation_id", container)));
    }

    Permalink permalink(String token, String post) {
        var node = call("GET", "/v1.0/" + post, token, Map.of("fields", "permalink,timestamp"));
        var url = URI.create(required(node, "permalink"));
        if (!"https".equals(url.getScheme()) || !List.of("www.threads.com", "www.threads.net", "threads.com", "threads.net").contains(url.getHost())) {
            throw new Failure();
        }
        return new Permalink(url.toString(), java.time.OffsetDateTime.parse(required(node, "timestamp")).toInstant());
    }

    private JsonNode call(String method, String path, String token, Map<String, String> params) {
        var arguments = form(params);
        try {
            var request = HttpRequest.newBuilder(URI.create(GRAPH + path + ("GET".equals(method) ? "?" + arguments : "")))
                    .timeout(Duration.ofSeconds(12)).header("Accept", "application/json");
            if (token != null) request.header("Authorization", "Bearer " + token);
            if ("POST".equals(method)) request.header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(arguments));
            var response = client.send(request.build(), HttpResponse.BodyHandlers.ofInputStream());
            try (var body = response.body()) {
                if (response.statusCode() != 200) throw new Failure();
                var bytes = body.readNBytes(65537);
                if (bytes.length > 65536) throw new Failure();
                try { return json.readTree(bytes); }
                catch (RuntimeException parse) { throw new Failure(); }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new Failure();
        } catch (java.io.IOException | IllegalArgumentException e) {
            throw new Failure();
        }
    }

    private static Token token(JsonNode node) {
        long lifetime = node.path("expires_in").asLong(0);
        if (lifetime < 3600 || lifetime > 90L * 86400) throw new Failure();
        return new Token(required(node, "access_token"), lifetime);
    }

    private static String required(JsonNode node, String field) {
        var value = node.path(field).asText("");
        if (value.isBlank()) throw new Failure();
        return value;
    }

    private static String id(JsonNode node) {
        var id = required(node, "id");
        if (!id.matches("[0-9]{1,32}")) throw new Failure();
        return id;
    }

    static String form(Map<String, String> params) {
        return params.entrySet().stream().map(e -> URLEncoder.encode(e.getKey(), StandardCharsets.UTF_8)
                + "=" + URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8)).collect(Collectors.joining("&"));
    }

    static class Failure extends RuntimeException {
        Failure() { super("Meta Threads 요청을 확인하지 못했습니다."); }
    }
}
