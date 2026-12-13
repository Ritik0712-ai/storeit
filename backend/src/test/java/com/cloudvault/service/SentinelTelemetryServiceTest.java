package com.cloudvault.service;

import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class SentinelTelemetryServiceTest {

    static class TestableSentinelService extends SentinelTelemetryService {
        final Map<String, String> fakeEnv = new HashMap<>();
        final List<Map<String, Object>> captured = new ArrayList<>();

        @Override
        protected String env(String key) {
            return fakeEnv.get(key);
        }

        @Override
        protected void dispatchAsync(URI uri, String key, Map<String, Object> event) {
            captured.add(event);
        }
    }

    @Test
    void pseudonymizesConsistentlyAcrossAuthAndFileOpsWithoutLeakingPii() {
        TestableSentinelService svc = new TestableSentinelService();
        svc.fakeEnv.put("SENTINEL_INGEST_URL", "https://sentinel-ai-api-13do.onrender.com/api/v1/ingest/events");
        svc.fakeEnv.put("SENTINEL_INGEST_KEY", "snt_live_test");
        svc.fakeEnv.put("SENTINEL_MODE", "STAGING");
        svc.fakeEnv.put("SENTINEL_APP_NAMESPACE", "storeit");
        svc.fakeEnv.put("SENTINEL_ACTOR_HMAC_KEY", "storeit-unit-test-hmac-key-32bytes");

        String failActor = svc.pseudonymizeActor("Alice@StoreIt.test");
        String okActor = svc.pseudonymizeActor(" alice@storeit.test ");
        assertEquals(failActor, okActor);
        assertTrue(failActor.matches("^usr_[0-9a-f]{24}$"));
        assertFalse(failActor.contains("alice"));

        Map<String, Object> rawAttrs = new LinkedHashMap<>();
        rawAttrs.put("download_url", "https://signed.example/secret-token");
        rawAttrs.put("password", "super-secret");
        rawAttrs.put("grantee_email", "bob@storeit.test");
        rawAttrs.put("note", "shared with bob@storeit.test");
        rawAttrs.put("item_count", 1);

        assertTrue(svc.emit("resource.downloaded", "success", "alice@storeit.test", "file", "file-1", rawAttrs, null));
        assertTrue(svc.emit("resource.public_shared", "success", "bob@storeit.test", "file", "file-2", Map.of("visibility", "public_link"), null));
        assertEquals(2, svc.captured.size());

        String dump = svc.captured.toString();
        assertFalse(dump.contains("storeit.test"), "raw email must never appear");
        assertFalse(dump.contains("secret-token"), "signed download URL must never appear");
        assertFalse(dump.contains("super-secret"), "password must never appear");
        assertTrue(dump.contains("[REDACTED_EMAIL]"));
    }

    @Test
    void enforcesTestAllowlistAndBlocksProductionByDefault() {
        TestableSentinelService svc = new TestableSentinelService();
        svc.fakeEnv.put("SENTINEL_INGEST_URL", "https://sentinel-ai-api-13do.onrender.com/api/v1/ingest/events");
        svc.fakeEnv.put("SENTINEL_INGEST_KEY", "snt_live_test");
        svc.fakeEnv.put("SENTINEL_ACTOR_HMAC_KEY", "storeit-unit-test-hmac-key-32bytes");

        svc.fakeEnv.put("SENTINEL_MODE", "TEST");
        svc.fakeEnv.put("SENTINEL_TEST_ALLOWLIST", "synth1@storeit.test");
        assertFalse(svc.emit("authentication.failure", "failure", "other@storeit.test", "http_endpoint", "/api/v1/auth/login", Map.of(), null));
        assertTrue(svc.emit("authentication.failure", "failure", "synth1@storeit.test", "http_endpoint", "/api/v1/auth/login", Map.of(), null));

        svc.fakeEnv.put("SENTINEL_MODE", "PRODUCTION");
        assertFalse(svc.emit("authentication.failure", "failure", "synth1@storeit.test", "http_endpoint", "/api/v1/auth/login", Map.of(), null));
    }
}
