package com.litetask.ai.application;

import com.litetask.ai.domain.AiOperation;
import org.springframework.stereotype.Component;

import java.util.EnumMap;
import java.util.Map;

/**
 * Central registry of system prompts keyed by {@link AiOperation}.
 * <p>
 * Implemented as a thin lookup so a future milestone can swap any of these for a
 * {@link org.springframework.ai.chat.prompt.PromptTemplate} with placeholders without touching
 * call sites. The current prompts contain {@code {} } characters (JSON shape hints) and so
 * are not rendered through Spring AI's template engine; they are returned verbatim.
 */
@Component
public class PromptTemplateRegistry {

    private final Map<AiOperation, String> systemPrompts = new EnumMap<>(AiOperation.class);

    public PromptTemplateRegistry() {
        systemPrompts.put(AiOperation.ASSIST, AiPrompts.ASSIST_SYSTEM);
        systemPrompts.put(AiOperation.ISSUES_GENERATE, AiPrompts.GENERATE_ISSUES_SYSTEM);
        systemPrompts.put(AiOperation.ISSUE_BREAKDOWN, AiPrompts.BREAKDOWN_SYSTEM);
        systemPrompts.put(AiOperation.ISSUE_SUMMARIZE, AiPrompts.SUMMARIZE_SYSTEM);
        systemPrompts.put(AiOperation.PROJECT_WEEKLY_REPORT, AiPrompts.WEEKLY_REPORT_SYSTEM);
    }

    /**
     * Return the system prompt registered for the given operation, falling back to the generic
     * assist prompt when no specific prompt is registered.
     *
     * @param op the AI operation to look up
     * @return the system prompt text
     */
    public String systemFor(AiOperation op) {
        return systemPrompts.getOrDefault(op, AiPrompts.ASSIST_SYSTEM);
    }

    /**
     * Variant that accepts template variables. Reserved for future templated prompts: the
     * current prompts have no placeholders, so {@code vars} is ignored and the raw text for
     * the operation is returned.
     *
     * @param op   the AI operation to look up
     * @param vars placeholder variables (currently unused)
     * @return the system prompt text
     */
    @SuppressWarnings("unused") // reserved for future templated prompts
    public String systemFor(AiOperation op, Map<String, Object> vars) {
        // Until a prompt actually has placeholders, we ignore vars and return the raw text.
        return systemFor(op);
    }
}
