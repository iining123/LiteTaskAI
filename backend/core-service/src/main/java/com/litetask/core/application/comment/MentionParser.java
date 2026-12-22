package com.litetask.core.application.comment;

import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Fallback @mention parser. MVP relies on the frontend passing explicit
 * mentionedUserIds; this only needs to catch the structured markdown form
 * {@code @[Name](user:uuid)} so mentions survive plain-text clients.
 */
@Component
public class MentionParser {

    private static final Pattern MENTION_PATTERN = Pattern.compile(
            "@\\[[^\\]]*\\]\\(user:([0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12})\\)"
    );

    public List<UUID> parseFromText(String content) {
        if (content == null || content.isBlank()) {
            return Collections.emptyList();
        }
        List<UUID> ids = new ArrayList<>();
        Matcher matcher = MENTION_PATTERN.matcher(content);
        while (matcher.find()) {
            try {
                ids.add(UUID.fromString(matcher.group(1)));
            } catch (IllegalArgumentException ignored) {
                // uuid-shaped but invalid — skip rather than fail the comment
            }
        }
        return ids;
    }
}
