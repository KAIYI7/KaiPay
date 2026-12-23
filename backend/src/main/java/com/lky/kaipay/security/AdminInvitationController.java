package com.lky.kaipay.security;

import com.lky.kaipay.common.api.ApiResponse;
import com.lky.kaipay.common.exception.ErrorCode;
import com.lky.kaipay.common.exception.InvalidRequestException;
import com.lky.kaipay.security.MerchantUserInvitations.CreatedInvitation;
import com.lky.kaipay.security.MerchantUserInvitations.Invitation;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import org.springframework.data.domain.Page;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Administrators invite merchant users and cancel invitations. Administrators themselves come from the operator command. */
@RestController
@RequestMapping("/v1/admin/invitations")
public class AdminInvitationController {
    private final MerchantUserInvitations invitations;

    public AdminInvitationController(MerchantUserInvitations invitations) { this.invitations = invitations; }

    @GetMapping
    public ApiResponse<Page<Invitation>> invitations(@RequestParam(defaultValue = "0") int page,
                                                     @RequestParam(defaultValue = "20") int size,
                                                     @RequestParam Map<String, String> parameters) {
        // A mistyped parameter must not quietly list everything.
        if (!Set.of("page", "size").containsAll(parameters.keySet()) || parameters.values().stream().anyMatch(String::isBlank)) {
            throw new InvalidRequestException(ErrorCode.UNSUPPORTED_QUERY_PARAMETER, "Unsupported or empty invitation query parameter");
        }
        return ApiResponse.success(invitations.invitations(page, size));
    }

    /** The answer carries the setup code. It is shown once and cannot be read again. */
    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public ApiResponse<CreatedInvitation> invite(@Valid @RequestBody InviteRequest request) {
        return ApiResponse.success(invitations.invite(request.username()));
    }

    @PostMapping("/{invitationId}/cancel")
    public ApiResponse<Invitation> cancel(@PathVariable UUID invitationId) {
        return ApiResponse.success(invitations.cancel(invitationId));
    }

    /** Other fields, a role among them, are ignored: an invitation always creates a merchant user. */
    record InviteRequest(@NotNull(message = "username is required") String username) {}
}
