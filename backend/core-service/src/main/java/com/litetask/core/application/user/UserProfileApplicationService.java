package com.litetask.core.application.user;

import com.litetask.common.security.CurrentUser;
import com.litetask.common.security.UserContextHolder;
import com.litetask.core.domain.user.UserProfileEntity;
import com.litetask.core.dto.request.UpdateProfileRequest;
import com.litetask.core.dto.response.UserProfileResponse;
import com.litetask.core.infrastructure.mapper.UserProfileMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.util.UUID;

/**
 * Use-case orchestration service for a user's profile. Profiles are lazily created on first
 * read or update when no row exists: the display name is derived from the authenticated
 * user's email (the local part, or the full address when it has no '@'), with a default
 * timezone of {@code Australia/Sydney} and locale of {@code zh-CN}.
 */
@Service
public class UserProfileApplicationService {

    private final UserProfileMapper userProfileMapper;

    public UserProfileApplicationService(UserProfileMapper userProfileMapper) {
        this.userProfileMapper = userProfileMapper;
    }

    /**
     * Returns the profile for {@code userId}, lazily creating a default profile when none
     * exists yet.
     *
     * @param userId profile owner
     * @return the profile
     */
    @Transactional
    public UserProfileResponse getProfile(UUID userId) {
        UserProfileEntity profile = userProfileMapper.selectById(userId);
        if (profile == null) {
            profile = createLazyProfile(userId);
        }
        return toResponse(profile);
    }

    /**
     * Applies the non-null fields of {@code request} (display name, avatar, timezone, locale)
     * to the profile for {@code userId}, lazily creating a default profile when none exists,
     * and returns the updated profile.
     *
     * @param userId  profile owner
     * @param request patch payload (null fields are left untouched)
     * @return the updated profile
     */
    @Transactional
    public UserProfileResponse updateProfile(UUID userId, UpdateProfileRequest request) {
        UserProfileEntity profile = userProfileMapper.selectById(userId);
        if (profile == null) {
            profile = createLazyProfile(userId);
        }
        if (request.displayName() != null && !request.displayName().trim().isEmpty()) {
            profile.setDisplayName(request.displayName().trim());
        }
        if (request.avatarFileId() != null) {
            profile.setAvatarFileId(request.avatarFileId());
        }
        if (request.timezone() != null && !request.timezone().trim().isEmpty()) {
            profile.setTimezone(request.timezone().trim());
        }
        if (request.locale() != null && !request.locale().trim().isEmpty()) {
            profile.setLocale(request.locale().trim());
        }
        userProfileMapper.updateById(profile);
        return toResponse(profile);
    }

    private UserProfileEntity createLazyProfile(UUID userId) {
        UserProfileEntity profile = new UserProfileEntity();
        profile.setUserId(userId);

        String displayName = "User";
        CurrentUser current = UserContextHolder.get();
        if (current != null && current.getEmail() != null) {
            String email = current.getEmail();
            if (email.contains("@")) {
                displayName = email.substring(0, email.indexOf("@"));
            } else {
                displayName = email;
            }
        }

        profile.setDisplayName(displayName);
        profile.setTimezone("Australia/Sydney");
        profile.setLocale("zh-CN");
        
        userProfileMapper.insert(profile);
        return userProfileMapper.selectById(userId);
    }

    private UserProfileResponse toResponse(UserProfileEntity profile) {
        String avatarUrl = null;
        if (profile.getAvatarFileId() != null) {
            avatarUrl = "/api/v1/files/download/" + profile.getAvatarFileId();
        }
        return new UserProfileResponse(
                profile.getUserId(),
                profile.getDisplayName(),
                profile.getAvatarFileId(),
                avatarUrl,
                profile.getTimezone(),
                profile.getLocale(),
                profile.getCreatedAt(),
                profile.getUpdatedAt()
        );
    }
}
