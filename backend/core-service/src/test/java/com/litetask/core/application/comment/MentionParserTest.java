package com.litetask.core.application.comment;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class MentionParserTest {

    private final MentionParser parser = new MentionParser();

    @Test
    void parsesStructuredMention() {
        UUID id = UUID.randomUUID();
        List<UUID> result = parser.parseFromText("hi @[Adam](user:" + id + ")");
        assertEquals(List.of(id), result);
    }

    @Test
    void parsesMultipleMentions() {
        UUID a = UUID.randomUUID();
        UUID b = UUID.randomUUID();
        List<UUID> result = parser.parseFromText(
                "@[Adam](user:" + a + ") and @[Bob](user:" + b + ")"
        );
        assertEquals(2, result.size());
        assertTrue(result.contains(a));
        assertTrue(result.contains(b));
    }

    @Test
    void returnsEmptyWhenNoMentions() {
        assertTrue(parser.parseFromText("just a normal comment").isEmpty());
        assertTrue(parser.parseFromText("").isEmpty());
        assertTrue(parser.parseFromText(null).isEmpty());
    }

    @Test
    void ignoresPlainAtHandlesWithoutStructuredForm() {
        // Bare @adam must not be mistaken for a structured mention.
        assertTrue(parser.parseFromText("@adam please review").isEmpty());
    }

    @Test
    void ignoresMalformedUuid() {
        // uuid-shaped placeholder but invalid hex -> skipped, not thrown.
        assertTrue(parser.parseFromText("@[X](user:zzzzzzzz-zzzz-zzzz-zzzz-zzzzzzzzzzz)").isEmpty());
    }
}
