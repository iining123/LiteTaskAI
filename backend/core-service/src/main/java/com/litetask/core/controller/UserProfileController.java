package com.litetask.core.controller;

import com.litetask.common.security.UserContextHolder;
import com.litetask.core.application.user.UserProfileApplicationService;
import com.litetask.core.dto.request.UpdateProfileRequest;
import com.litetask.core.dto.response.UserProfileResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.*;
import java.util.UUID;

/**
 * Current-user profile endpoints under {@code /api/v1/users}: get and update the profile of the
 * authenticated user resolved from {@link UserContextHolder}. Delegates to
 * {@link UserProfileApplicationService}.
 */
@RestController
@RequestMapping("/api/v1/users")
@Tag(name = "Core - User Profiles", description = "Current user's profile")
public class UserProfileController {

    private final UserProfileApplicationService userProfileApplicationService;

    public UserProfileController(UserProfileApplicationService userProfileApplicationService) {
        this.userProfileApplicationService = userProfileApplicationService;
    }

    @GetMapping("/me")
    @Operation(summary = "Get my profile")
    public UserProfileResponse getMyProfile() {
        UUID userId = UserContextHolder.get().getUserId();
        return userProfileApplicationService.getProfile(userId);
    }

    @PatchMapping("/me")
    @Operation(summary = "Update my profile")
    public UserProfileResponse updateMyProfile(@RequestBody UpdateProfileRequest request) {
        UUID userId = UserContextHolder.get().getUserId();
        return userProfileApplicationService.updateProfile(userId, request);
    }
}
