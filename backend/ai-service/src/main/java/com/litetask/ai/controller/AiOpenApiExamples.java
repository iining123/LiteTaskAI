package com.litetask.ai.controller;

/**
 * OpenAPI example payload constants used by {@link AiAssistController}.
 * Kept in its own class because Swagger {@code @ExampleObject(value=...)} requires
 * compile-time string constants.
 */
final class AiOpenApiExamples {

    private AiOpenApiExamples() {
    }

    static final String ASSIST_REQUEST = "{\n" +
            "  \"prompt\": \"How do I configure flyway for the ai schema?\",\n" +
            "  \"projectId\": \"6d33b4d2-7e9a-4f3c-8e1c-1a2b3c4d5e6f\",\n" +
            "  \"workspaceId\": null,\n" +
            "  \"conversationId\": null\n" +
            "}";

    static final String ASSIST_RESPONSE = "{\n" +
            "  \"code\": 0, \"message\": \"success\",\n" +
            "  \"data\": {\n" +
            "    \"conversationId\": \"a3a8e4e5-2c4f-4d2c-8a1b-aa11bb22cc33\",\n" +
            "    \"content\": \"Use spring.flyway.schemas=ai and Flyway will manage migrations.\",\n" +
            "    \"provider\": \"openai\", \"model\": \"gpt-4o-mini\",\n" +
            "    \"promptTokens\": 21, \"completionTokens\": 18, \"totalTokens\": 39\n" +
            "  }\n" +
            "}";

    /**
     * Documentation-only sample of the SSE event sequence emitted by /assist/stream.
     * Token-by-token deltas are intentionally summarized; we never advertise raw model
     * output as a Swagger example.
     */
    static final String STREAM_RESPONSE =
            "event: metadata\n" +
            "data: {\"conversationId\":\"a3a8e4e5-...\",\"provider\":\"ollama\",\"model\":\"gemma\",\"timeoutSeconds\":120}\n\n" +
            "event: delta\n" +
            "data: {\"text\":\"Hello\"}\n\n" +
            "event: delta\n" +
            "data: {\"text\":\" world\"}\n\n" +
            "event: done\n" +
            "data: {\"finishReason\":\"stop\",\"totalChars\":11,\"deltaCount\":2,\"totalTokens\":33}\n\n" +
            "// On upstream failure the stream ends with an error event instead of done:\n" +
            "// event: error\n" +
            "// data: {\"errorCode\":\"AI_PROVIDER_TIMEOUT\",\"message\":\"ai.provider.timeout\"}\n";

    static final String GENERATE_REQUEST = "{\n" +
            "  \"projectId\": \"6d33b4d2-7e9a-4f3c-8e1c-1a2b3c4d5e6f\",\n" +
            "  \"requirement\": \"Build a login flow with email + password and forgot-password.\",\n" +
            "  \"expectedCount\": 5\n" +
            "}";

    static final String GENERATE_RESPONSE = "{\n" +
            "  \"code\": 0, \"message\": \"success\",\n" +
            "  \"data\": {\n" +
            "    \"conversationId\": \"a3a8e4e5-2c4f-4d2c-8a1b-aa11bb22cc33\",\n" +
            "    \"suggestions\": [\n" +
            "      {\"title\": \"Login API\", \"description\": \"POST /api/v1/auth/login\",\n" +
            "       \"priority\": \"HIGH\", \"labels\": [\"backend\"]},\n" +
            "      {\"title\": \"Forgot password email\", \"description\": \"Send reset link\",\n" +
            "       \"priority\": \"MEDIUM\", \"labels\": [\"backend\", \"email\"]}\n" +
            "    ],\n" +
            "    \"provider\": \"openai\", \"model\": \"gpt-4o-mini\", \"totalTokens\": 312\n" +
            "  }\n" +
            "}";

    static final String BREAKDOWN_REQUEST = "{\n" +
            "  \"hint\": \"focus on backend tasks\",\n" +
            "  \"maxSubIssues\": 4\n" +
            "}";

    static final String BREAKDOWN_RESPONSE = "{\n" +
            "  \"code\": 0, \"message\": \"success\",\n" +
            "  \"data\": {\n" +
            "    \"conversationId\": \"a3a8e4e5-2c4f-4d2c-8a1b-aa11bb22cc33\",\n" +
            "    \"issueId\": \"7e44b4d2-aa9a-4f3c-8e1c-bbbbccccdddd\",\n" +
            "    \"subIssues\": [\n" +
            "      {\"title\": \"Add password hash column\", \"description\": \"\",\n" +
            "       \"priority\": \"HIGH\", \"labels\": []}\n" +
            "    ],\n" +
            "    \"provider\": \"openai\", \"model\": \"gpt-4o-mini\", \"totalTokens\": 180\n" +
            "  }\n" +
            "}";

    static final String SUMMARY_REQUEST = "{\n" +
            "  \"comments\": \"Latest 3 comments concatenated by the caller (optional).\"\n" +
            "}";

    static final String SUMMARY_RESPONSE = "{\n" +
            "  \"code\": 0, \"message\": \"success\",\n" +
            "  \"data\": {\n" +
            "    \"conversationId\": \"a3a8e4e5-2c4f-4d2c-8a1b-aa11bb22cc33\",\n" +
            "    \"content\": \"- Login API not deployed\\n- Email queue blocked on SMTP creds\",\n" +
            "    \"provider\": \"openai\", \"model\": \"gpt-4o-mini\",\n" +
            "    \"promptTokens\": 412, \"completionTokens\": 52, \"totalTokens\": 464\n" +
            "  }\n" +
            "}";

    static final String WEEKLY_REQUEST = "{\n" +
            "  \"activitySummary\": \"42 issues moved this week. 7 new contributors.\",\n" +
            "  \"issuesSummary\": \"3 critical bugs open, 1 stalled\"\n" +
            "}";

    static final String WEEKLY_RESPONSE = "{\n" +
            "  \"code\": 0, \"message\": \"success\",\n" +
            "  \"data\": {\n" +
            "    \"conversationId\": \"a3a8e4e5-2c4f-4d2c-8a1b-aa11bb22cc33\",\n" +
            "    \"content\": \"# Highlights\\n...\\n# Risks\\n...\\n# Next Week\\n...\",\n" +
            "    \"provider\": \"openai\", \"model\": \"gpt-4o-mini\",\n" +
            "    \"promptTokens\": 234, \"completionTokens\": 187, \"totalTokens\": 421\n" +
            "  }\n" +
            "}";

    static final String ERR_INPUT_EMPTY = "{\"code\":40010,\"message\":\"ai.input.empty\",\"traceId\":\"...\"}";
    static final String ERR_FORBIDDEN = "{\"code\":40310,\"message\":\"ai.resource.forbidden\",\"traceId\":\"...\"}";
    static final String ERR_CONV_NOT_FOUND = "{\"code\":40410,\"message\":\"ai.conversation.notFound\",\"traceId\":\"...\"}";
    static final String ERR_QUOTA = "{\"code\":40300,\"message\":\"ai.quota.exceeded\",\"traceId\":\"...\"}";
    static final String ERR_PROVIDER = "{\"code\":50300,\"message\":\"ai.provider.failure\",\"traceId\":\"...\"}";
    static final String ERR_TIMEOUT = "{\"code\":50310,\"message\":\"ai.provider.timeout\",\"traceId\":\"...\"}";
    static final String ERR_PARSE_FAILURE = "{\"code\":50320,\"message\":\"ai.output.parseFailure\",\"traceId\":\"...\"}";

    static final String PROVIDER_CURRENT_RESPONSE = "{\n" +
            "  \"code\": 0, \"message\": \"success\",\n" +
            "  \"data\": {\n" +
            "    \"provider\": \"ollama\",\n" +
            "    \"baseUrl\": \"http://localhost:11434/v1\",\n" +
            "    \"chatModel\": \"gemma4-e2b-128k\",\n" +
            "    \"contextWindow\": 131072,\n" +
            "    \"maxOutputTokens\": 4096,\n" +
            "    \"timeout\": \"PT3M\",\n" +
            "    \"supportsStream\": true,\n" +
            "    \"supportsJsonMode\": false,\n" +
            "    \"profile\": \"ollama-local\"\n" +
            "  }\n" +
            "}";

    // ---- M12 RAG ----
    // NOTE: RAG examples deliberately carry NO document full text, full chunk, embedding vector,
    // full user question or full model answer — only scope ids and source metadata.

    static final String RAG_ASK_REQUEST = "{\n" +
            "  \"question\": \"登录接口的入参有哪些？\",\n" +
            "  \"topK\": 5,\n" +
            "  \"conversationId\": null\n" +
            "}";

    static final String RAG_ASK_RESPONSE = "{\n" +
            "  \"code\": 0, \"message\": \"success\",\n" +
            "  \"data\": {\n" +
            "    \"answer\": \"根据项目资料，登录接口的入参为 email 与 password。\",\n" +
            "    \"sources\": [\n" +
            "      {\"sourceType\":\"ISSUE\",\"sourceId\":\"7e44b4d2-aa9a-4f3c-8e1c-bbbbccccdddd\",\"chunkIndex\":0,\"title\":\"实现登录接口\",\"score\":0.82}\n" +
            "    ],\n" +
            "    \"conversationId\": \"a3a8e4e5-2c4f-4d2c-8a1b-aa11bb22cc33\"\n" +
            "  }\n" +
            "}";

    /** RAG search returned no sources — the model is not called. */
    static final String RAG_ASK_NO_EVIDENCE = "{\n" +
            "  \"code\": 0, \"message\": \"success\",\n" +
            "  \"data\": {\n" +
            "    \"answer\": \"当前项目资料中没有找到依据\",\n" +
            "    \"sources\": [],\n" +
            "    \"conversationId\": null\n" +
            "  }\n" +
            "}";

    static final String RAG_REINDEX_REQUEST = "{\n" +
            "  \"sourceTypes\": [\"ISSUE\", \"COMMENT\"]\n" +
            "}";

    static final String RAG_REINDEX_RESPONSE = "{\n" +
            "  \"code\": 0, \"message\": \"success\",\n" +
            "  \"data\": {\n" +
            "    \"projectId\": \"6d33b4d2-7e9a-4f3c-8e1c-1a2b3c4d5e6f\",\n" +
            "    \"total\": 12,\n" +
            "    \"reindexed\": 12,\n" +
            "    \"failed\": 0,\n" +
            "    \"note\": \"M12 reindexes Issues, Comments and Project Documents.\"\n" +
            "  }\n" +
            "}";

    static final String ERR_RAG_UNSUPPORTED = "{\"code\":41501,\"message\":\"ai.rag.unsupportedDocument\",\"traceId\":\"...\"}";
    static final String ERR_RAG_EXTRACTION = "{\"code\":50330,\"message\":\"ai.rag.extractionFailed\",\"traceId\":\"...\"}";
    static final String ERR_RAG_EMBEDDING = "{\"code\":50340,\"message\":\"ai.rag.embeddingFailed\",\"traceId\":\"...\"}";
    /** Project document has not finished indexing yet (status PENDING) — answer unavailable. */
    static final String ERR_RAG_DOC_NOT_INDEXED = "{\"code\":50331,\"message\":\"ai.rag.documentNotIndexed\",\"traceId\":\"...\"}";
}
