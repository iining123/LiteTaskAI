package com.litetask.infra.controller;

import com.litetask.common.web.exception.GlobalExceptionHandler;
import com.litetask.common.web.response.ApiResponseAdvice;
import com.litetask.infra.application.file.DownloadResult;
import com.litetask.infra.application.file.FileAccessService;
import com.litetask.infra.application.file.FileApplicationService;
import com.litetask.infra.infrastructure.filter.UserContextFilter;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.test.web.servlet.MockMvc;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Download / inline-view headers of {@code GET /api/v1/files/{fileId}/download}. */
@WebMvcTest(controllers = FileController.class)
@Import({GlobalExceptionHandler.class, ApiResponseAdvice.class, UserContextFilter.class})
class FileControllerDownloadTest {

    private static final String USER_HEADER = "X-User-Id";

    @Autowired private MockMvc mockMvc;

    @MockBean private FileApplicationService fileApplicationService;
    @MockBean private FileAccessService fileAccessService;

    private final UUID fileId = UUID.randomUUID();
    private final UUID userId = UUID.randomUUID();

    private void stream(String filename, String contentType, String body) {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        when(fileAccessService.download(eq(fileId), eq(userId), anyBoolean()))
                .thenReturn(new DownloadResult.StreamDownload(
                        new ByteArrayInputStream(bytes), filename, contentType, (long) bytes.length));
    }

    @Test
    void default_isAttachment_andAllowsRedirect() throws Exception {
        stream("report.pdf", "application/pdf", "%PDF");

        mockMvc.perform(get("/api/v1/files/{id}/download", fileId).header(USER_HEADER, userId.toString()))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Disposition",
                        "attachment; filename=\"report.pdf\"; filename*=UTF-8''report.pdf"))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"));

        verify(fileAccessService).download(fileId, userId, true);
    }

    @Test
    void inline_pdf_isInline_andAlwaysStreams() throws Exception {
        stream("report.pdf", "application/pdf", "%PDF");

        mockMvc.perform(get("/api/v1/files/{id}/download", fileId)
                        .param("disposition", "inline")
                        .header(USER_HEADER, userId.toString()))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Type", "application/pdf"))
                .andExpect(header().string("Content-Disposition",
                        "inline; filename=\"report.pdf\"; filename*=UTF-8''report.pdf"));

        verify(fileAccessService).download(fileId, userId, false);
    }

    @Test
    void inline_markdown_isServedAsUtf8PlainText() throws Exception {
        stream("notes.md", "text/markdown", "# hi");

        mockMvc.perform(get("/api/v1/files/{id}/download", fileId)
                        .param("disposition", "inline")
                        .header(USER_HEADER, userId.toString()))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Type", "text/plain;charset=UTF-8"))
                .andExpect(content().string("# hi"));
    }

    @Test
    void inline_html_staysAttachment() throws Exception {
        // HTML (or SVG) rendered on our origin could run script, so it is never served inline.
        stream("page.html", "text/html", "<script>alert(1)</script>");

        mockMvc.perform(get("/api/v1/files/{id}/download", fileId)
                        .param("disposition", "inline")
                        .header(USER_HEADER, userId.toString()))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Disposition",
                        "attachment; filename=\"page.html\"; filename*=UTF-8''page.html"));
    }

    @Test
    void missingContentType_fallsBackToOctetStream() throws Exception {
        stream("blob.bin", null, "x");

        mockMvc.perform(get("/api/v1/files/{id}/download", fileId).header(USER_HEADER, userId.toString()))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Type", "application/octet-stream"));
    }

    @Test
    void presignedDownload_redirects() throws Exception {
        when(fileAccessService.download(fileId, userId, true))
                .thenReturn(new DownloadResult.PresignedDownload(URI.create("https://files.example.com/b/k?sig")));

        mockMvc.perform(get("/api/v1/files/{id}/download", fileId).header(USER_HEADER, userId.toString()))
                .andExpect(status().isFound())
                .andExpect(header().string("Location", "https://files.example.com/b/k?sig"));
    }

    @Test
    void contentDisposition_nonAsciiName_hasAsciiFallbackAndUtf8Name() {
        String header = FileController.contentDisposition(false, "Résumé \"final\".pdf");

        assertThat(header).isEqualTo(
                "attachment; filename=\"R_sum_ _final_.pdf\"; filename*=UTF-8''"
                        + "R%C3%A9sum%C3%A9%20%22final%22.pdf");
    }
}
