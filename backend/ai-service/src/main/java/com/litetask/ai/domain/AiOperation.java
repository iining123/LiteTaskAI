package com.litetask.ai.domain;

/** Logical AI operation tags. Used for log enrichment, quota partitioning and prompt routing. */
public enum AiOperation {
    /** Single-shot free-form assistant chat. */
    ASSIST,
    /** Streaming variant of {@link #ASSIST}. M11 SSE flow. */
    ASSIST_STREAM,
    /** Generate suggested issues from a requirement. */
    ISSUES_GENERATE,
    /** Break a parent issue into suggested sub-issues. */
    ISSUE_BREAKDOWN,
    /** Summarize an issue's canonical title and description. */
    ISSUE_SUMMARIZE,
    /** Produce a weekly report for a project. */
    PROJECT_WEEKLY_REPORT,
    /** M12 RAG project Q&A over the vector store. */
    PROJECT_ASK
}
