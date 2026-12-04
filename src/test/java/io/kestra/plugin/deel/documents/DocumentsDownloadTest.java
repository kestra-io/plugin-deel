package io.kestra.plugin.deel.documents;

import io.kestra.core.models.executions.LogEntry;
import io.kestra.core.models.property.Property;
import io.kestra.core.queues.QueueFactoryInterface;
import io.kestra.core.queues.QueueInterface;
import io.kestra.core.runners.RunContext;
import io.kestra.core.runners.RunContextFactory;
import io.kestra.core.utils.IdUtils;
import io.kestra.plugin.deel.AbstractDeelTest;
import io.kestra.plugin.deel.MockDeelController;
import jakarta.inject.Inject;
import jakarta.inject.Named;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.event.Level;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;
import static org.junit.jupiter.api.Assertions.assertThrows;

class DocumentsDownloadTest extends AbstractDeelTest {

    @BeforeAll
    static void startServer() {
    }

    @AfterAll
    static void stopServer() {
    }

    @BeforeEach
    void relaxFetchChecks() {
        Download.fetchChecksRelaxedForTests = true;
    }

    @AfterEach
    void restoreFetchChecks() {
        Download.fetchChecksRelaxedForTests = false;
    }

    @Inject
    @Named(QueueFactoryInterface.WORKERTASKLOG_NAMED)
    private QueueInterface<LogEntry> logQueue;

    private static final String CONTRACT_ID = "123E4567";
    private static final String DOCUMENT_ID = "123e4567-e89b-12d3-a456-426614174000";

    private Download buildTask() {
        return Download.builder()
            .id(IdUtils.create())
            .type(Download.class.getName())
            .logLevel(Level.DEBUG)
            .apiToken(Property.ofValue("test-token"))
            .baseUrl(Property.ofValue("http://localhost:" + embeddedServer.getPort() + "/mock"))
            .contractId(Property.ofValue(CONTRACT_ID))
            .documentId(Property.ofValue(DOCUMENT_ID))
            .build();
    }

    @Test
    void testDownloadDocumentSuccess() throws Exception {
        byte[] pdfContent = "%PDF-1.4 fake pdf content".getBytes(StandardCharsets.UTF_8);
        String fileUrl = "http://localhost:" + embeddedServer.getPort() + "/mock/files/doc.pdf";

        String response = """
            {
                "data": {
                    "url": "%s",
                    "created_at": "2025-09-16T11:54:06.763Z",
                    "updated_at": "2025-09-16T11:54:50.168Z"
                }
            }
            """.formatted(fileUrl);

        MockDeelController.stubResponse(response);
        MockDeelController.stubBinary(pdfContent);

        RunContextFactory factory = applicationContext.getBean(RunContextFactory.class);
        RunContext runContext = factory.of();

        Download.Output output = buildTask().run(runContext);

        assertThat(output.getUri(), notNullValue());
        assertThat(output.getContractId(), is(CONTRACT_ID));
        assertThat(output.getDocumentId(), is(DOCUMENT_ID));
        assertThat(output.getSize(), is((long) pdfContent.length));
        assertThat(output.getUri().toString(), containsString(".pdf"));

        byte[] stored = runContext.storage().getFile(output.getUri()).readAllBytes();
        assertThat(stored, is(pdfContent));
        assertThat(MockDeelController.binaryRequested, is(true));

        assertThat(MockDeelController.headers.get("authorization"), is("Bearer test-token"));
        assertThat(MockDeelController.headers.get("x-version"), is("2026-01-01"));
    }

    @Test
    void testDownloadDocumentNeverLogsSignedUrl() throws Exception {
        byte[] pdfContent = "%PDF-1.4 fake pdf content".getBytes(StandardCharsets.UTF_8);
        String fileUrl = "http://localhost:" + embeddedServer.getPort() + "/mock/files/doc.pdf?X-Signature=secret-sig";

        MockDeelController.stubResponse("""
            {"data": {"url": "%s", "created_at": "2025-09-16T11:54:06.763Z", "updated_at": "2025-09-16T11:54:50.168Z"}}
            """.formatted(fileUrl));
        MockDeelController.stubBinary(pdfContent);

        var task = buildTask();
        Download.Output output;
        List<String> logs;
        try (var capture = new CapturedTaskLogs(applicationContext.getBean(RunContextFactory.class), logQueue, task)) {
            output = task.run(capture.runContext());
            capture.awaitMessage("/mock/");
            logs = capture.messages();
        }

        assertThat(output.getSize(), is((long) pdfContent.length));
        assertThat(logs, hasItem(containsString("/mock/")));
        assertThat(logs, everyItem(not(containsString("secret-sig"))));
        assertThat(MockDeelController.binaryRequested, is(true));
    }

    @Test
    void testDownloadDocumentNotFound() {
        MockDeelController.stubError(404, "Not Found");

        RunContextFactory factory = applicationContext.getBean(RunContextFactory.class);
        RunContext runContext = factory.of();

        Exception e = assertThrows(Exception.class, () -> buildTask().run(runContext));
        assertThat(e.getMessage(), containsString("404"));
    }

    @Test
    void testDownloadDocumentUnauthorized() {
        MockDeelController.stubError(401, "Unauthorized");

        RunContextFactory factory = applicationContext.getBean(RunContextFactory.class);
        RunContext runContext = factory.of();

        Exception e = assertThrows(Exception.class, () -> buildTask().run(runContext));
        assertThat(e.getMessage(), containsString("Authentication failed"));
    }

    @Test
    void testDownloadDocumentForbidden() {
        MockDeelController.stubError(403, "Forbidden");

        RunContextFactory factory = applicationContext.getBean(RunContextFactory.class);
        RunContext runContext = factory.of();

        Exception e = assertThrows(Exception.class, () -> buildTask().run(runContext));
        assertThat(e.getMessage(), containsString("Access forbidden"));
    }

    @Test
    void testExtensionForContentType() {
        assertThat(Download.extensionForContentType("application/pdf"), is("pdf"));
        assertThat(Download.extensionForContentType("application/pdf; charset=utf-8"), is("pdf"));
        assertThat(Download.extensionForContentType("application/octet-stream"), is("bin"));
        assertThat(Download.extensionForContentType(null), is("bin"));
        assertThat(Download.extensionForContentType("application/unknown-type"), is("bin"));
    }
}
