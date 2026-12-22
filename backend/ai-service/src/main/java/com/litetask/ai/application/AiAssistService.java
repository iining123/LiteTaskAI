package com.litetask.ai.application;

import com.litetask.ai.domain.AiErrorCode;
import com.litetask.ai.domain.AiOperation;
import com.litetask.ai.dto.request.AssistRequest;
import com.litetask.ai.dto.request.BreakdownIssueRequest;
import com.litetask.ai.dto.request.GenerateIssuesRequest;
import com.litetask.ai.dto.request.SummarizeIssueRequest;
import com.litetask.ai.dto.request.WeeklyReportRequest;
import com.litetask.ai.dto.response.AiTextResponse;
import com.litetask.ai.dto.response.BreakdownResponse;
import com.litetask.ai.dto.response.GenerateIssuesResponse;
import com.litetask.ai.infrastructure.client.AiCoreClient;
import com.litetask.common.ai.ModelProperties;
import com.litetask.common.core.exception.BizException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.converter.BeanOutputConverter;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Application-service orchestration for the synchronous AI assist endpoints: general assist,
 * issue generation, parent-issue breakdown, issue summarization and weekly project reports.
 * All flows authorize the caller via {@link AiPermissionService}, assemble system/user prompts
 * through {@link PromptTemplateRegistry} and delegate the provider call to
 * {@link ChatInvocationService}. Structured-output operations parse the raw reply with Spring
 * AI's {@link BeanOutputConverter} and map parse failures onto a single failure usage log entry.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AiAssistService {

    private final ChatInvocationService chatInvocationService;
    private final AiPermissionService permissionService;
    private final PromptTemplateRegistry promptRegistry;
    private final ModelProperties modelProperties;

    private static final BeanOutputConverter<SuggestedIssuesEnvelope> SUGGESTED_ISSUES_CONVERTER =
            new BeanOutputConverter<>(SuggestedIssuesEnvelope.class);

    /**
     * Run a free-form assist request. Requires a current user; requests carrying a projectId
     * additionally require project access. The reply and usage are persisted by
     * {@link ChatInvocationService#invoke}.
     *
     * @param req the assist request (prompt, optional workspace/project/conversation ids)
     * @return the assistant's text reply with provider/model metadata
     */
    public AiTextResponse assist(AssistRequest req) {
        permissionService.requireCurrentUser();
        if (req.projectId() != null) {
            permissionService.requireProjectAccess(req.projectId());
        }
        return chatInvocationService.invoke(ChatInvocationService.InvocationContext.builder()
                .operation(AiOperation.ASSIST)
                .systemPrompt(promptRegistry.systemFor(AiOperation.ASSIST))
                .userPrompt(req.prompt())
                .workspaceId(req.workspaceId())
                .projectId(req.projectId())
                .conversationId(req.conversationId())
                .build());
    }

    /**
     * Generate a list of suggested issues from a free-text requirement. The raw model reply is
     * parsed as structured JSON via {@link BeanOutputConverter}; a parse failure is recorded as
     * a single failure usage log entry before throwing.
     *
     * @param req the generation request (requirement, optional expected count)
     * @return the parsed suggested issues plus conversation id and token usage
     */
    public GenerateIssuesResponse generateIssues(GenerateIssuesRequest req) {
        permissionService.requireProjectAccess(req.projectId());

        int n = req.expectedCount() == null ? 5 : Math.max(1, Math.min(20, req.expectedCount()));
        String userPrompt = """
                Project requirement:
                %s

                Produce around %d small, actionable issues.
                """.formatted(req.requirement(), n);

        ChatInvocationService.InvocationContext invocationContext =
                ChatInvocationService.InvocationContext.builder()
                        .operation(AiOperation.ISSUES_GENERATE)
                        .systemPrompt(systemPromptWithFormat(promptRegistry.systemFor(AiOperation.ISSUES_GENERATE),
                                SUGGESTED_ISSUES_CONVERTER))
                        .userPrompt(userPrompt)
                        .projectId(req.projectId())
                        .build();

        ChatInvocationService.InvocationResult raw = chatInvocationService.invokeRaw(invocationContext);
        SuggestedIssuesEnvelope parsed = parseStructured(invocationContext, raw, SUGGESTED_ISSUES_CONVERTER);
        return new GenerateIssuesResponse(
                raw.conversationId(),
                toSuggestedList(parsed),
                modelProperties.getProvider(),
                modelProperties.getChatModel(),
                raw.totalTokens()
        );
    }

    /**
     * Decompose a parent issue into sub-issues. The canonical title/description are fetched
     * from core-service (never trusted from the caller), then the model reply is parsed as
     * structured JSON.
     *
     * @param issueId the parent issue id
     * @param req optional hint and maximum sub-issue count
     * @return the parsed sub-issues plus conversation id and token usage
     */
    public BreakdownResponse breakdown(UUID issueId, BreakdownIssueRequest req) {
        permissionService.requireIssueAccess(issueId);
        AiCoreClient.IssueContext issueContext = permissionService.fetchIssueContext(issueId);

        int n = req == null || req.maxSubIssues() == null ? 5 : Math.max(1, Math.min(15, req.maxSubIssues()));
        String hint = req == null || req.hint() == null ? "" : req.hint();
        String userPrompt = """
                Parent issue title: %s
                Parent issue description: %s
                Hint: %s

                Produce up to %d sub-issues.
                """.formatted(issueContext.title(),
                issueContext.description() == null ? "" : issueContext.description(),
                hint, n);

        ChatInvocationService.InvocationContext invocationContext =
                ChatInvocationService.InvocationContext.builder()
                        .operation(AiOperation.ISSUE_BREAKDOWN)
                        .systemPrompt(systemPromptWithFormat(promptRegistry.systemFor(AiOperation.ISSUE_BREAKDOWN),
                                SUGGESTED_ISSUES_CONVERTER))
                        .userPrompt(userPrompt)
                        .projectId(issueContext.projectId())
                        .workspaceId(issueContext.workspaceId())
                        .issueId(issueId)
                        .build();

        ChatInvocationService.InvocationResult raw = chatInvocationService.invokeRaw(invocationContext);
        SuggestedIssuesEnvelope parsed = parseStructured(invocationContext, raw, SUGGESTED_ISSUES_CONVERTER);
        return new BreakdownResponse(
                raw.conversationId(),
                issueId,
                toSuggestedList(parsed),
                modelProperties.getProvider(),
                modelProperties.getChatModel(),
                raw.totalTokens()
        );
    }

    /**
     * Produce a short executive summary of an issue. The canonical title/description always
     * come from core-service to prevent prompt injection; caller-supplied comments are only
     * used as additional context.
     *
     * @param issueId the issue to summarize
     * @param req optional caller-supplied comments
     * @return the summary text with provider/model metadata
     */
    public AiTextResponse summarize(UUID issueId, SummarizeIssueRequest req) {
        permissionService.requireIssueAccess(issueId);
        AiCoreClient.IssueContext issueContext = permissionService.fetchIssueContext(issueId);

        // Caller-supplied comments are still acceptable as additional context, but the
        // canonical title/description always come from core-service to prevent prompt
        // injection of arbitrary issue content the user does not actually own.
        String comments = req == null || req.comments() == null ? "" : req.comments();
        String userPrompt = """
                Issue title: %s
                Description:
                %s

                Recent comments:
                %s
                """.formatted(issueContext.title(),
                issueContext.description() == null ? "" : issueContext.description(),
                comments);

        return chatInvocationService.invoke(ChatInvocationService.InvocationContext.builder()
                .operation(AiOperation.ISSUE_SUMMARIZE)
                .systemPrompt(promptRegistry.systemFor(AiOperation.ISSUE_SUMMARIZE))
                .userPrompt(userPrompt)
                .workspaceId(issueContext.workspaceId())
                .projectId(issueContext.projectId())
                .issueId(issueId)
                .build());
    }

    /**
     * Generate a weekly Markdown project report from supplied activity and issue summaries.
     *
     * @param projectId the project to report on (access-checked)
     * @param req activity and issues summaries
     * @return the report text with provider/model metadata
     */
    public AiTextResponse weeklyReport(UUID projectId, WeeklyReportRequest req) {
        permissionService.requireProjectAccess(projectId);

        String userPrompt = """
                Activity summary:
                %s

                Issues summary:
                %s
                """.formatted(req.activitySummary() == null ? "" : req.activitySummary(),
                req.issuesSummary() == null ? "" : req.issuesSummary());

        return chatInvocationService.invoke(ChatInvocationService.InvocationContext.builder()
                .operation(AiOperation.PROJECT_WEEKLY_REPORT)
                .systemPrompt(promptRegistry.systemFor(AiOperation.PROJECT_WEEKLY_REPORT))
                .userPrompt(userPrompt)
                .projectId(projectId)
                .build());
    }

    /**
     * Append the Spring AI structured-output format hint to the static system prompt.
     * BeanOutputConverter generates a deterministic JSON-schema description that the
     * model will follow.
     */
    private static String systemPromptWithFormat(String basePrompt, BeanOutputConverter<?> converter) {
        return basePrompt + "\n\n" + converter.getFormat();
    }

    /**
     * Convert the raw assistant text to a typed result via Spring AI's
     * {@link BeanOutputConverter}, then commit exactly one usage_log entry:
     * <ul>
     *   <li>on parse success: ask {@link ChatInvocationService#recordSuccess} to write
     *       the success row</li>
     *   <li>on parse failure: ask {@link ChatInvocationService#recordParseFailure} to
     *       write the failure row</li>
     * </ul>
     * Because {@link ChatInvocationService#invokeRaw} intentionally does NOT persist a
     * success usage_log entry, the two paths here are mutually exclusive and the operation
     * ends up with exactly one row in {@code ai_usage_logs}.
     */
    private <T> T parseStructured(ChatInvocationService.InvocationContext invocationContext,
                                  ChatInvocationService.InvocationResult raw,
                                  BeanOutputConverter<T> converter) {
        try {
            T parsed = converter.convert(raw.content());
            if (parsed == null) {
                throw new IllegalStateException("BeanOutputConverter returned null");
            }
            chatInvocationService.recordSuccess(invocationContext, raw);
            return parsed;
        } catch (RuntimeException ex) {
            // Record the parse failure as the single failure usage_log entry. The
            // exception class is logged; the raw model response is never logged.
            log.warn("AI structured output parse failed: operation={} exception={}",
                    invocationContext.operation(), ex.getClass().getSimpleName());
            chatInvocationService.recordParseFailure(invocationContext, raw, ex);
            throw new BizException(AiErrorCode.AI_OUTPUT_PARSE_FAILURE);
        }
    }

    private static List<GenerateIssuesResponse.SuggestedIssue> toSuggestedList(SuggestedIssuesEnvelope env) {
        if (env == null || env.items() == null) {
            return List.of();
        }
        List<GenerateIssuesResponse.SuggestedIssue> out = new ArrayList<>(env.items().size());
        for (SuggestedIssueDto item : env.items()) {
            out.add(new GenerateIssuesResponse.SuggestedIssue(
                    item.title() == null ? "" : item.title(),
                    item.description() == null ? "" : item.description(),
                    item.priority() == null ? "MEDIUM" : item.priority(),
                    item.labels() == null ? List.of() : item.labels()
            ));
        }
        return out;
    }

    /** Envelope mirrored by the AI prompt; consumed by Spring AI BeanOutputConverter. */
    public record SuggestedIssuesEnvelope(List<SuggestedIssueDto> items) {
    }

    /** DTO mirroring one {@code items} entry of the strict-JSON shape expected by the AI prompt. */
    public record SuggestedIssueDto(String title, String description, String priority, List<String> labels) {
    }
}
