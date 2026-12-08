package com.cloudvault.controller;

import com.cloudvault.dto.AuthDTO;
import com.cloudvault.entity.User;
import com.cloudvault.service.AuthService;
import com.cloudvault.service.ProfilePictureService;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.List;
import java.util.concurrent.Semaphore;
import com.fasterxml.jackson.databind.ObjectMapper;

@RestController
@RequestMapping("/api/v1/auth")
@RequiredArgsConstructor
public class AuthController {

    // Sentinel AI security telemetry
    private static final HttpClient SENTINEL_CLIENT =
            HttpClient.newBuilder()
                    .connectTimeout(Duration.ofSeconds(60))
                    .build();

    private static final ObjectMapper SENTINEL_JSON =
            new ObjectMapper();

    private static final Semaphore SENTINEL_LIMIT =
            new Semaphore(8);

    private void emitSentinelEvent(String email, boolean success) {
        String url = System.getenv("SENTINEL_INGEST_URL");
        String key = System.getenv("SENTINEL_INGEST_KEY");
        String testEmail = System.getenv("SENTINEL_TEST_EMAIL");

        if (url == null || url.isBlank()
                || key == null || key.isBlank()
                || testEmail == null || testEmail.isBlank()
                || email == null
                || !testEmail.trim().equalsIgnoreCase(email.trim())) {
            return;
        }

        if (!SENTINEL_LIMIT.tryAcquire()) {
            System.out.println("[Sentinel] Telemetry capacity reached");
            return;
        }

        try {
            if (!"https".equalsIgnoreCase(URI.create(url).getScheme())) {
                throw new IllegalArgumentException("HTTPS required");
            }

            Map<String, Object> event = Map.of(
                "schema_version", "1.0",
                "event_id", UUID.randomUUID().toString(),
                "occurred_at", Instant.now().toString(),
                "type", success
                    ? "authentication.success"
                    : "authentication.failure",
                "outcome", success ? "success" : "failure",
                "actor", Map.of(
                    "id", "storeit-test-user",
                    "type", "user"
                ),
                "resource", Map.of(
                    "id", "/api/v1/auth/login",
                    "type", "endpoint"
                ),
                "attributes", Map.of(
                    "source", "storeit",
                    "framework", "spring-boot",
                    "synthetic", true
                )
            );

            String body = SENTINEL_JSON.writeValueAsString(
                Map.of("events", List.of(event))
            );

            HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(75))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + key)
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();

            SENTINEL_CLIENT.sendAsync(
                request, HttpResponse.BodyHandlers.discarding()
            ).whenComplete((response, error) -> {
                SENTINEL_LIMIT.release();

                if (error != null) {
                    System.out.println("[Sentinel] Connection unavailable");
                } else if (response.statusCode() == 202) {
                    System.out.println("[Sentinel] Event accepted");
                } else {
                    System.out.println("[Sentinel] Delivery failed: "
                        + response.statusCode());
                }
            });

        } catch (Exception e) {
            SENTINEL_LIMIT.release();
            System.out.println("[Sentinel] Telemetry unavailable");
        }
    }

    

    private final AuthService authService;
    private final ProfilePictureService profilePictureService;

    // Frontend and backend live on different domains (vercel.app / onrender.com),
    // so this cookie is cross-site: it must be SameSite=None + Secure or the
    // browser silently drops it and /auth/refresh never receives it.
    private ResponseCookie buildRefreshCookie(String value, int maxAgeSeconds) {
        return ResponseCookie.from("refresh_token", value)
                .httpOnly(true)
                .secure(true)
                .sameSite("None")
                .path("/api/v1/auth/refresh")
                .maxAge(maxAgeSeconds)
                .build();
    }

    @PostMapping("/register")
    public ResponseEntity<AuthDTO.AuthResponse> register(@Valid @RequestBody AuthDTO.RegisterRequest request) {
        AuthDTO.AuthResponse authResponse = authService.register(request);
        return ResponseEntity.ok()
                .header(HttpHeaders.SET_COOKIE, buildRefreshCookie(authResponse.getRefreshToken(), 7 * 24 * 60 * 60).toString())
                .body(authResponse);
    }

   
    @PostMapping("/login")
    public ResponseEntity<AuthDTO.AuthResponse> login(
            @Valid @RequestBody AuthDTO.LoginRequest request) {

        try {
            AuthDTO.AuthResponse authResponse =
                    authService.login(request);

            emitSentinelEvent(request.getEmail(), true);

            return ResponseEntity.ok()
                    .header(
                        HttpHeaders.SET_COOKIE,
                        buildRefreshCookie(
                            authResponse.getRefreshToken(),
                            7 * 24 * 60 * 60
                        ).toString()
                    )
                    .body(authResponse);

        } catch (IllegalArgumentException ex) {

            if ("Invalid credentials".equals(ex.getMessage())) {
                emitSentinelEvent(request.getEmail(), false);
            }

            throw ex;
        }
    }

    @PostMapping("/logout")
    public ResponseEntity<Void> logout(@AuthenticationPrincipal User user) {
        if (user != null) {
            authService.logout(user.getId());
        }
        return ResponseEntity.ok()
                .header(HttpHeaders.SET_COOKIE, buildRefreshCookie("", 0).toString())
                .build();
    }

    @PostMapping("/refresh")
    public ResponseEntity<AuthDTO.RefreshResponse> refresh(HttpServletRequest request) {
        Cookie[] cookies = request.getCookies();
        String refreshToken = null;
        if (cookies != null) {
            for (Cookie cookie : cookies) {
                if ("refresh_token".equals(cookie.getName())) {
                    refreshToken = cookie.getValue();
                    break;
                }
            }
        }

        if (refreshToken == null) {
            return ResponseEntity.status(401).build();
        }

        AuthDTO.RefreshResponse response = authService.refresh(refreshToken);
        return ResponseEntity.ok(response);
    }

    @GetMapping("/me")
    public ResponseEntity<AuthDTO.UserResponse> getMe(@AuthenticationPrincipal User user) {
        return ResponseEntity.ok(authService.getCurrentUser(user));
    }

    @PostMapping("/oauth2/callback")
    public ResponseEntity<AuthDTO.AuthResponse> oauthCallback(@Valid @RequestBody AuthDTO.OAuth2CallbackRequest request) {
        AuthDTO.AuthResponse authResponse = authService.loginWithGoogle(request.getCode(), request.getRedirectUri());
        return ResponseEntity.ok()
                .header(HttpHeaders.SET_COOKIE, buildRefreshCookie(authResponse.getRefreshToken(), 7 * 24 * 60 * 60).toString())
                .body(authResponse);
    }

    @PatchMapping("/profile")
    public ResponseEntity<AuthDTO.UserResponse> updateProfile(
            @AuthenticationPrincipal User user,
            @Valid @RequestBody AuthDTO.UpdateProfileRequest request) {
        AuthDTO.UserResponse response = authService.updateProfile(user.getId(), request);
        return ResponseEntity.ok(response);
    }

    @PostMapping("/profile/picture")
    public ResponseEntity<Map<String, String>> uploadProfilePicture(
            @AuthenticationPrincipal User user,
            @RequestParam("file") org.springframework.web.multipart.MultipartFile file) {
        String publicUrl = profilePictureService.uploadProfilePicture(user.getId(), file);
        return ResponseEntity.ok(Map.of("profilePictureUrl", publicUrl));
    }
}
