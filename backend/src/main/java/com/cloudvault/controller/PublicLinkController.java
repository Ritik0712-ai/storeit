package com.cloudvault.controller;

import com.cloudvault.dto.ShareDTO;
import com.cloudvault.entity.User;
import com.cloudvault.service.SentinelTelemetryService;
import com.cloudvault.service.ShareService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

@RestController
@RequestMapping("/api/v1/public-links")
@RequiredArgsConstructor
public class PublicLinkController {

    private final ShareService shareService;
    private final SentinelTelemetryService sentinelTelemetry;

    @PostMapping
    public ResponseEntity<ShareDTO.PublicLinkResponse> createPublicLink(
            @AuthenticationPrincipal User user,
            @Valid @RequestBody ShareDTO.CreatePublicLinkRequest request,
            HttpServletRequest httpRequest) {
        ShareDTO.PublicLinkResponse response = shareService.createPublicLink(user.getId(), request);
        // Metadata-only DLP telemetry: never transmit share token or password
        sentinelTelemetry.emit(
                "resource.public_shared", "success", user.getEmail(),
                request.getResourceType() != null ? request.getResourceType().toLowerCase() : "file",
                request.getResourceId() != null ? request.getResourceId().toString() : "unknown",
                Map.of("visibility", "public_link", "has_expiry", request.getExpiresAt() != null, "password_protected", request.getPassword() != null && !request.getPassword().isBlank()),
                httpRequest
        );
        return ResponseEntity.ok(response);
    }

    @GetMapping("/{token}")
    public ResponseEntity<ShareDTO.PublicLinkInfoResponse> getPublicLinkInfo(
            @PathVariable String token) {
        ShareDTO.PublicLinkInfoResponse response = shareService.getPublicLinkInfo(token);
        return ResponseEntity.ok(response);
    }

    @PostMapping("/{token}/verify")
    public ResponseEntity<Map<String, Boolean>> verifyPassword(
            @PathVariable String token,
            @RequestBody Map<String, String> body) {
        String password = body.get("password");
        boolean valid = shareService.verifyPublicLinkPassword(token, password);
        return ResponseEntity.ok(Map.of("valid", valid));
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<Void> revokePublicLink(
            @AuthenticationPrincipal User user,
            @PathVariable java.util.UUID id,
            HttpServletRequest httpRequest) {
        shareService.revokePublicLink(user.getId(), id);
        sentinelTelemetry.emit(
                "resource.sharing_changed", "success", user.getEmail(),
                "public_link", id.toString(),
                Map.of("action", "public_link_revoked"), httpRequest
        );
        return ResponseEntity.noContent().build();
    }
}
