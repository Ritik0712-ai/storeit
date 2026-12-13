package com.cloudvault.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.stereotype.Service;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

/**
 * Application-wide, non-blocking Sentinel AI security telemetry service for StoreIt.
 *
 * Supports TEST, STAGING, and PRODUCTION modes (PRODUCTION disabled unless explicitly authorised),
 * keyed HMAC-SHA256 actor pseudonymisation, bounded async delivery, rate limiting, and strict
 * scrubbing of raw emails, passwords, tokens, signed URLs, and file contents.
 */
@Service
public class SentinelTelemetryService {

    public static final String EMITTED_ATTR = "com.cloudvault.sentinel.emitted";

    private static final Set<String> ALLOWED_MODES = Set.of("TEST", "STAGING", "PRODUCTION");
    private static final Set<String> LOW_RISK_EVENTS = Set.of("resource.accessed", "integration.heartbeat");
    private static final Pattern SENSITIVE_KEY_RE = Pattern.compile(
            "^(password|passwd|secret|token|access_?token|refresh_?token|api_?key|authorization|bearer|jwt|cookie|"
                    + "session_?cookie|private_?key|credential|download_?url|signed_?url|public_?url|share_?token|"
                    + "file_?content|file_?body|raw_?body|email|user_?email|actor_?email|grantee_?email)$",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern EMAIL_VALUE_RE = Pattern.compile(
            "\\b[A-Z0-9._%+-]+@[A-Z0-9.-]+\\.[A-Z]{2,}\\b",
            Pattern.CASE_INSENSITIVE
    );

    private static final int MAX_EVENTS_PER_SEC = 40;

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(30))
            .build();
    private final ExecutorService executor = new ThreadPoolExecutor(
            1, 2, 30L, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(200),
            r -> {
                Thread t = new Thread(r, "sentinel-telemetry");
                t.setDaemon(true);
                return t;
            },
            new ThreadPoolExecutor.DiscardOldestPolicy()
    );

    private volatile long windowStartMs = System.currentTimeMillis();
    private final AtomicInteger windowCount = new AtomicInteger(0);

    protected String env(String key) {
        return System.getenv(key);
    }

    public String getMode() {
        String raw = env("SENTINEL_MODE");
        if (raw == null || raw.isBlank()) return "TEST";
        String upper = raw.trim().toUpperCase(Locale.ROOT);
        return ALLOWED_MODES.contains(upper) ? upper : "TEST";
    }

    public String getNamespace() {
        String ns = env("SENTINEL_APP_NAMESPACE");
        return (ns == null || ns.isBlank()) ? "storeit" : ns.trim().toLowerCase(Locale.ROOT);
    }

    /**
     * Produces a stable, application-scoped pseudonymous actor ID using keyed HMAC-SHA256.
     * Raw email addresses are never transmitted to Sentinel AI.
     */
    public String pseudonymizeActor(String rawIdentifier) {
        String hmacKey = env("SENTINEL_ACTOR_HMAC_KEY");
        if (rawIdentifier == null || rawIdentifier.isBlank() || hmacKey == null || hmacKey.isBlank()) {
            return null;
        }
        try {
            String normalized = getNamespace() + ":" + rawIdentifier.trim().toLowerCase(Locale.ROOT);
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(hmacKey.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] digest = mac.doFinal(normalized.getBytes(StandardCharsets.UTF_8));
            return "usr_" + HexFormat.of().formatHex(digest).substring(0, 24);
        } catch (Exception e) {
            return null;
        }
    }

    public String pseudonymizeIp(String ip) {
        String hmacKey = env("SENTINEL_ACTOR_HMAC_KEY");
        if (ip == null || ip.isBlank() || hmacKey == null || hmacKey.isBlank()) {
            return null;
        }
        try {
            String normalized = getNamespace() + ":ip:" + ip.trim().toLowerCase(Locale.ROOT);
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(hmacKey.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] digest = mac.doFinal(normalized.getBytes(StandardCharsets.UTF_8));
            return "ip_" + HexFormat.of().formatHex(digest).substring(0, 16);
        } catch (Exception e) {
            return null;
        }
    }

    public Map<String, Object> scrubAttributes(Map<String, Object> input) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (input == null) return out;
        for (Map.Entry<String, Object> entry : input.entrySet()) {
            String k = entry.getKey();
            Object v = entry.getValue();
            if (k == null || SENSITIVE_KEY_RE.matcher(k).matches()) {
                continue;
            }
            if (v instanceof String s) {
                String cleaned = EMAIL_VALUE_RE.matcher(s).replaceAll("[REDACTED_EMAIL]");
                out.put(k, cleaned.length() > 512 ? cleaned.substring(0, 512) : cleaned);
            } else if (v instanceof Number || v instanceof Boolean || v == null) {
                out.put(k, v);
            }
        }
        return out;
    }

    private boolean allowRate() {
        long now = System.currentTimeMillis();
        if (now - windowStartMs >= 1000L) {
            windowStartMs = now;
            windowCount.set(0);
        }
        return windowCount.incrementAndGet() <= MAX_EVENTS_PER_SEC;
    }

    private boolean passesTestAllowlist(String mode, String rawActorId) {
        if (!"TEST".equals(mode)) return true;
        String rawList = env("SENTINEL_TEST_ALLOWLIST");
        if (rawList == null || rawList.isBlank()) return true;
        if (rawActorId == null || rawActorId.isBlank()) return false;
        String needle = rawActorId.trim().toLowerCase(Locale.ROOT);
        for (String item : rawList.split(",")) {
            if (needle.equals(item.trim().toLowerCase(Locale.ROOT))) return true;
        }
        return false;
    }

    public boolean emit(
            String type,
            String outcome,
            String rawActorId,
            String resourceType,
            String resourceId,
            Map<String, Object> attributes,
            HttpServletRequest request
    ) {
        String url = env("SENTINEL_INGEST_URL");
        String key = env("SENTINEL_INGEST_KEY");
        String hmacKey = env("SENTINEL_ACTOR_HMAC_KEY");
        if (url == null || url.isBlank() || key == null || key.isBlank() || hmacKey == null || hmacKey.isBlank()) {
            return false;
        }

        String mode = getMode();
        if ("PRODUCTION".equals(mode) && !"true".equalsIgnoreCase(env("SENTINEL_ALLOW_PRODUCTION"))) {
            return false;
        }
        if (!passesTestAllowlist(mode, rawActorId)) {
            return false;
        }
        if (LOW_RISK_EVENTS.contains(type)) {
            double rate = 1.0;
            try {
                String sr = env("SENTINEL_LOW_RISK_SAMPLE_RATE");
                if (sr != null && !sr.isBlank()) rate = Double.parseDouble(sr);
            } catch (NumberFormatException ignored) {}
            if (rate < 1.0 && ThreadLocalRandom.current().nextDouble() > rate) {
                return false;
            }
        }
        if (!allowRate()) {
            return false;
        }

        URI uri;
        try {
            uri = URI.create(url.trim());
            boolean isHttps = "https".equalsIgnoreCase(uri.getScheme());
            boolean isLocal = "http".equalsIgnoreCase(uri.getScheme())
                    && ("localhost".equalsIgnoreCase(uri.getHost()) || "127.0.0.1".equals(uri.getHost()));
            if (!isHttps && !isLocal) return false;
        } catch (Exception e) {
            return false;
        }

        Map<String, Object> safeAttrs = scrubAttributes(attributes);
        safeAttrs.put("source", getNamespace());
        safeAttrs.put("framework", "spring-boot");
        safeAttrs.put("monitoring_mode", mode);
        if (request != null) {
            String ipHash = pseudonymizeIp(request.getRemoteAddr());
            if (ipHash != null) safeAttrs.put("ip_hash", ipHash);
            request.setAttribute(EMITTED_ATTR, Boolean.TRUE);
        }

        String actorId = pseudonymizeActor(rawActorId);
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("schema_version", "1.0");
        event.put("event_id", UUID.randomUUID().toString());
        event.put("occurred_at", Instant.now().toString());
        event.put("type", type);
        event.put("outcome", outcome);
        if (actorId != null) {
            event.put("actor", Map.of("id", actorId, "type", "user"));
        }
        if (resourceId != null && !resourceId.isBlank()) {
            event.put("resource", Map.of(
                    "type", (resourceType == null || resourceType.isBlank()) ? "http_endpoint" : resourceType,
                    "id", resourceId.length() > 256 ? resourceId.substring(0, 256) : resourceId
            ));
        }
        event.put("attributes", safeAttrs);

        dispatchAsync(uri, key.trim(), event);
        return true;
    }

    protected void dispatchAsync(URI uri, String key, Map<String, Object> event) {
        executor.execute(() -> {
            try {
                String body = objectMapper.writeValueAsString(Map.of("events", List.of(event)));
                long timeoutSec = 65L;
                try {
                    String t = env("SENTINEL_TIMEOUT_SECONDS");
                    if (t != null && !t.isBlank()) timeoutSec = Math.max(4L, Long.parseLong(t));
                } catch (NumberFormatException ignored) {}

                HttpRequest req = HttpRequest.newBuilder(uri)
                        .timeout(Duration.ofSeconds(timeoutSec))
                        .header("Content-Type", "application/json")
                        .header("Authorization", "Bearer " + key)
                        .POST(HttpRequest.BodyPublishers.ofString(body))
                        .build();

                for (int attempt = 1; attempt <= 2; attempt++) {
                    try {
                        HttpResponse<Void> resp = httpClient.send(req, HttpResponse.BodyHandlers.discarding());
                        if (resp.statusCode() < 500 && resp.statusCode() != 429) {
                            break;
                        }
                    } catch (Exception ignored) {
                        /* non-blocking: never disrupt StoreIt requests */
                    }
                    if (attempt == 1) {
                        try { Thread.sleep(300L); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
                    }
                }
            } catch (Exception ignored) {
                /* isolated from host application */
            }
        });
    }
}
