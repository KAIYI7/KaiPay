package com.lky.kaipay.security;

import com.lky.kaipay.common.api.ApiResponse;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/v1/auth")
public class AuthController {
    private final ResourceAccess access;
    private final DemoIdentityStore identities;
    private final MerchantUserInvitations invitations;
    public AuthController(ResourceAccess access, DemoIdentityStore identities, MerchantUserInvitations invitations) {
        this.access = access;
        this.identities = identities;
        this.invitations = invitations;
    }
    @GetMapping("/csrf") public ApiResponse<CsrfResponse> csrf(CsrfToken token) {
        return ApiResponse.success(new CsrfResponse(token.getToken(), token.getHeaderName()));
    }
    @GetMapping("/me") public ApiResponse<SessionResponse> me() {
        var principal = access.principal();
        return ApiResponse.success(new SessionResponse(principal.id(), principal.username(),
                List.of(principal.role()), access.isAdmin() ? List.of() : identities.memberships(principal.id())));
    }
    /**
     * Creates the merchant user an administrator invited, with the password the person chose. It does not sign in.
     * InvitationFormFilter has already checked that the form has exactly these fields.
     */
    @PostMapping("/accept-invitation") public ResponseEntity<Void> acceptInvitation(HttpServletRequest request) {
        invitations.accept(request.getParameter("username"), request.getParameter("code"), request.getParameter("password"));
        return ResponseEntity.noContent().build();
    }
    public record CsrfResponse(String token, String headerName) {}
    public record SessionResponse(UUID id, String username, List<String> roles,
                                  List<DemoIdentityStore.MerchantMembership> merchants) {}
}
