package com.litetask.ai.rag;

import com.litetask.ai.testsupport.InMemoryVectorStore;
import com.litetask.ai.testsupport.StubChatModel;
import com.litetask.ai.testsupport.StubEmbeddingModel;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.vectorstore.QuestionAnswerAdvisor;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Demonstrates the Spring AI Advisor API (M12 requirement): {@link QuestionAnswerAdvisor}
 * retrieves context from the {@link VectorStore} and augments the prompt before the chat call.
 * Uses the in-memory {@link InMemoryVectorStore} + {@link StubChatModel} so no provider is needed.
 */
class RagQuestionAnswerAdvisorTest {

    @Test
    void questionAnswerAdvisorRetrievesAndAugmentsContext() {
        StubEmbeddingModel embeddingModel = new StubEmbeddingModel();
        VectorStore vectorStore = new InMemoryVectorStore(embeddingModel);

        UUID sourceId = UUID.randomUUID();
        Map<String, Object> metadata = Map.of(
                RagDocumentBuilder.META_WORKSPACE_ID, "ws",
                RagDocumentBuilder.META_PROJECT_ID, "proj",
                RagDocumentBuilder.META_SOURCE_TYPE, RagSourceType.ISSUE.name(),
                RagDocumentBuilder.META_SOURCE_ID, sourceId.toString(),
                RagDocumentBuilder.META_CHUNK_INDEX, 0,
                RagDocumentBuilder.META_TITLE, "login spec");
        vectorStore.add(List.of(new Document("登录接口接收 email 与 password 两个参数", metadata)));

        ChatModel chatModel = new StubChatModel().respondWith(prompt -> {
            // The advisor augments the user prompt with retrieved context; assert the prompt the
            // model actually receives contains the indexed document text.
            String text = prompt.getInstructions().stream()
                    .map(m -> m.getText() == null ? "" : m.getText())
                    .reduce("", String::concat);
            return text.contains("登录接口接收 email 与 password") ? "ANSWER: email 与 password" : "ANSWER: none";
        });

        QuestionAnswerAdvisor advisor = QuestionAnswerAdvisor.builder(vectorStore)
                .searchRequest(SearchRequest.builder().topK(3).similarityThreshold(0.0).build())
                .build();

        ChatClient client = ChatClient.builder(chatModel).defaultAdvisors(advisor).build();

        String answer = client.prompt()
                .user("登录接口入参有哪些")
                .call()
                .content();

        assertThat(answer).contains("email 与 password");
    }
}
