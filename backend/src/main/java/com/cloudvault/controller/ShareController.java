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
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/shares")
@RequiredArgsConstructor
public class ShareController {

    private final ShareService shareService;
    private final SentinelTelemetryService sentinelTelemetry;

    @PostMapping
    public ResponseEntity<ShareDTO.ShareResponse> createShare(
            @AuthenticationPrincipal User user,
            @Valid @RequestBody ShareDTO.CreateShareRequest request,
            HttpServletRequest httpRequest) {
        ShareDTO.ShareResponse response = shareService.createShare(user.getId(), request);
        // Metadata-only: never transmit grantee raw email
        sentinelTelemetry.emit(
                "resource.sharing_changed", "success", user.getEmail(),
                request.getResourceType() != null ? request.getResourceType().toLowerCase() : "file",
                request.getResourceId() != null ? request.getResourceId().toString() : "unknown",
                Map.of("action", "share_granted", "role", request.getRole() != null ? request.getRole() : "viewer"),
                httpRequest
        );
        return ResponseEntity.ok(response);
    }

    @GetMapping("/shared-with-me")
    public ResponseEntity<java.util.List<ShareDTO.ShareResponse>> getSharedWithMe(
            @AuthenticationPrincipal User user) {
        java.util.List<ShareDTO.ShareResponse> response = shareService.getSharedWithMe(user.getId());
        return ResponseEntity.ok(response);
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<Void> revokeShare(
            @AuthenticationPrincipal User user,
            @PathVariable UUID id,
            HttpServletRequest httpRequest) {
        shareService.revokeShare(user.getId(), id);
        sentinelTelemetry.emit(
                "resource.sharing_changed", "success", user.getEmail(),
                "share", id.toString(),
                Map.of("action", "share_revoked"), httpRequest
        );
        return ResponseEntity.noContent().build();
    }
}
