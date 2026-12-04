package io.kestra.plugin.deel.documents;

import io.kestra.core.models.executions.LogEntry;
import io.kestra.core.models.property.Property;
import io.kestra.core.queues.QueueFactoryInterface;
import io.kestra.core.queues.QueueInterface;
import io.kestra.core.runners.RunContextFactory;
import io.kestra.core.utils.IdUtils;
import io.kestra.plugin.deel.AbstractDeelTest;
import io.kestra.plugin.deel.Basic407ProxyServer;
import jakarta.inject.Inject;
import jakarta.inject.Named;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.event.Level;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;
import static org.junit.jupiter.api.Assertions.assertThrows;

class DocumentsDownloadProxyTest extends AbstractDeelTest {

    private static final String API_BASE_URL = "http://deel.example.test/rest";
    private static final String FILE_URL = "http://files.example.test/signed/doc.pdf?X-Signature=secret-sig";
    private static final byte[] PDF = "%PDF-1.4 fake pdf content".getBytes(StandardCharsets.UTF_8);

    private static final String API_RESPONSE = """
        {"data": {"url": "%s", "created_at": "2025-09-16T11:54:06.763Z", "updated_at": "2025-09-16T11:54:50.168Z"}}
        """.formatted(FILE_URL);

    private static Basic407ProxyServer.Response respond(String uri) {
        return uri.startsWith("http://files.example.test/")
            ? new Basic407ProxyServer.Response("application/pdf", PDF)
            : Basic407ProxyServer.Response.json(API_RESPONSE);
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

    private Download task(Basic407ProxyServer proxy, String password) {
        return Download.builder()
            .id(IdUtils.create())
            .type(Download.class.getName())
            .logLevel(Level.DEBUG)
            .apiToken(Property.ofValue("test-token"))
            .baseUrl(Property.ofValue(API_BASE_URL))
            .contractId(Property.ofValue("123E4567"))
            .documentId(Property.ofValue("123e4567-e89b-12d3-a456-426614174000"))
            .proxy(proxy.configuration(password))
            .build();
    }

    @Test
    void bothCallsGoThroughProxyAndFileRequestCarriesNoDeelHeaders() throws Exception {
        try (var proxy = new Basic407ProxyServer(DocumentsDownloadProxyTest::respond)) {
            var factory = applicationContext.getBean(RunContextFactory.class);
            var runContext = factory.of();
            var task = task(proxy, Basic407ProxyServer.PASSWORD);

            Download.Output output;
            List<String> logs;
            try (var capture = new CapturedTaskLogs(factory, logQueue, task)) {
                output = task.run(capture.runContext());
                capture.awaitMessage(API_BASE_URL);
                logs = capture.messages();
            }

            assertThat(logs, hasItem(containsString(API_BASE_URL)));
            assertThat(logs, everyItem(not(containsString("secret-sig"))));

            assertThat(output.getUri().toString(), containsString(".pdf"));
            assertThat(output.getSize(), is((long) PDF.length));
            assertThat(runContext.storage().getFile(output.getUri()).readAllBytes(), is(PDF));

            assertThat(proxy.authorized(), hasSize(2));
            var api = proxy.authorized().getFirst();
            assertThat(api.requestUri(), startsWith(API_BASE_URL));
            assertThat(api.headers().get("authorization"), is("Bearer test-token"));

            var file = proxy.authorized().get(1);
            assertThat(file.requestUri(), startsWith("http://files.example.test/signed/doc.pdf"));
            assertThat(file.headers().get("proxy-authorization"), notNullValue());
            assertThat(file.headers().containsKey("authorization"), is(false));
            assertThat(file.headers().containsKey("x-version"), is(false));
        }
    }

    @Test
    void wrongProxyPasswordFailsOnApiCall() throws Exception {
        try (var proxy = new Basic407ProxyServer(DocumentsDownloadProxyTest::respond)) {
            var runContext = applicationContext.getBean(RunContextFactory.class).of();

            var e = assertThrows(Exception.class, () -> task(proxy, "wrong").run(runContext));

            assertThat(e.getMessage(), containsString("Proxy authentication failed (407)"));
        }
    }

    @Test
    void failedFileDownloadNeverLeaksUrlOrBody() throws Exception {
        var errorBody = "<Error>signature secret-signature expired</Error>".getBytes(StandardCharsets.UTF_8);
        try (var proxy = new Basic407ProxyServer(uri -> uri.startsWith("http://files.example.test/")
            ? new Basic407ProxyServer.Response(403, "application/xml", errorBody)
            : Basic407ProxyServer.Response.json(API_RESPONSE))) {
            var runContext = applicationContext.getBean(RunContextFactory.class).of();

            var e = assertThrows(IllegalStateException.class, () -> task(proxy, Basic407ProxyServer.PASSWORD).run(runContext));

            assertThat(e.getMessage(), is("Document download failed with HTTP 403"));
            assertThat(e.getCause(), nullValue());
        }
    }
}
