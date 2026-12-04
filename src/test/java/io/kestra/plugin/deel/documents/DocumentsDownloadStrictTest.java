package io.kestra.plugin.deel.documents;

import io.kestra.core.models.executions.LogEntry;
import io.kestra.core.models.property.Property;
import io.kestra.core.queues.QueueFactoryInterface;
import io.kestra.core.queues.QueueInterface;
import io.kestra.core.runners.RunContextFactory;
import io.kestra.core.utils.IdUtils;
import io.kestra.plugin.deel.AbstractDeelTest;
import io.kestra.plugin.deel.Basic407ProxyServer;
import io.kestra.plugin.deel.MockDeelController;
import jakarta.inject.Inject;
import jakarta.inject.Named;
import org.junit.jupiter.api.Test;
import org.slf4j.event.Level;

import java.nio.charset.StandardCharsets;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Runs with the default, strict fetch checks (the other download tests relax them).
 */
class DocumentsDownloadStrictTest extends AbstractDeelTest {

    private static final String SIGNATURE = "X-Signature=secret-sig";

    @Inject
    @Named(QueueFactoryInterface.WORKERTASKLOG_NAMED)
    private QueueInterface<LogEntry> logQueue;

    private Download.DownloadBuilder<?, ?> task() {
        return Download.builder()
            .id(IdUtils.create())
            .type(Download.class.getName())
            .logLevel(Level.DEBUG)
            .apiToken(Property.ofValue("test-token"))
            .baseUrl(Property.ofValue("http://localhost:" + embeddedServer.getPort() + "/mock"))
            .contractId(Property.ofValue("123E4567"))
            .documentId(Property.ofValue("123e4567-e89b-12d3-a456-426614174000"));
    }

    private void stubFileUrl(String url) {
        MockDeelController.stubResponse("""
            {"data": {"url": "%s", "created_at": "2025-09-16T11:54:06.763Z", "updated_at": "2025-09-16T11:54:50.168Z"}}
            """.formatted(url));
        MockDeelController.stubBinary("%PDF-1.4".getBytes(StandardCharsets.UTF_8));
    }

    private String filePath() {
        return "localhost:" + embeddedServer.getPort() + "/mock/files/doc.pdf?" + SIGNATURE;
    }

    @Test
    void httpUrlIsRefusedWithoutFetching() throws Exception {
        stubFileUrl("http://" + filePath());
        var task = task().build();

        try (var capture = new CapturedTaskLogs(applicationContext.getBean(RunContextFactory.class), logQueue, task)) {
            var e = assertThrows(IllegalStateException.class, () -> task.run(capture.runContext()));

            assertThat(e.getMessage(), containsString("not https"));
            assertThat(e.getMessage(), not(containsString("secret-sig")));
            assertThat(e.getMessage(), not(containsString("localhost")));
            assertThat(MockDeelController.binaryRequested, is(false));
            capture.awaitMessage("Downloading document");
            assertThat(capture.messages(), everyItem(not(containsString("secret-sig"))));
        }
    }

    @Test
    void privateOrLocalAddressesAreRefusedWithoutConnecting() {
        var runContext = applicationContext.getBean(RunContextFactory.class).of();

        for (var host : new String[]{"127.0.0.1", "localhost", "169.254.169.254", "10.0.0.5", "192.168.1.10", "172.16.0.1", "0.0.0.0", "[::1]", "[fe80::1]", "[fc00::1]"}) {
            stubFileUrl("https://" + host + ":" + embeddedServer.getPort() + "/mock/files/doc.pdf?" + SIGNATURE);

            var e = assertThrows(IllegalStateException.class, () -> task().build().run(runContext), host);

            assertThat(host, e.getMessage(), is(PublicAddressDnsResolver.REFUSED_MESSAGE));
            assertThat(host, MockDeelController.binaryRequested, is(false));
        }
    }

    @Test
    void withProxyHttpUrlIsRefusedAndHttpsUrlIsSentToTheProxy() throws Exception {
        try (var proxy = new Basic407ProxyServer(uri -> Basic407ProxyServer.Response.json("""
            {"data": {"url": "https://files.example.test/signed/doc.pdf?%s"}}
            """.formatted(SIGNATURE)))) {
            var runContext = applicationContext.getBean(RunContextFactory.class).of();
            var withProxy = Download.builder()
                .apiToken(Property.ofValue("test-token"))
                .baseUrl(Property.ofValue("http://deel.example.test/rest"))
                .contractId(Property.ofValue("123E4567"))
                .documentId(Property.ofValue("123e4567-e89b-12d3-a456-426614174000"))
                .proxy(proxy.configuration())
                .build();

            var e = assertThrows(IllegalStateException.class, () -> withProxy.run(runContext));

            // The https check passed and the target host was handed to the proxy, which cannot tunnel TLS here.
            assertThat(e.getMessage(), not(containsString("not https")));
            assertThat(e.getMessage(), not(containsString("secret-sig")));
            assertThat(e.getMessage(), not(containsString("files.example.test")));
            assertThat(proxy.authorized().size() + proxy.rejected(), greaterThan(1));
        }

        try (var proxy = new Basic407ProxyServer(uri -> Basic407ProxyServer.Response.json("""
            {"data": {"url": "http://files.example.test/signed/doc.pdf?%s"}}
            """.formatted(SIGNATURE)))) {
            var runContext = applicationContext.getBean(RunContextFactory.class).of();
            var withProxy = Download.builder()
                .apiToken(Property.ofValue("test-token"))
                .baseUrl(Property.ofValue("http://deel.example.test/rest"))
                .contractId(Property.ofValue("123E4567"))
                .documentId(Property.ofValue("123e4567-e89b-12d3-a456-426614174000"))
                .proxy(proxy.configuration())
                .build();

            var e = assertThrows(IllegalStateException.class, () -> withProxy.run(runContext));

            assertThat(e.getMessage(), containsString("not https"));
            assertThat(proxy.authorized(), hasSize(1));
        }
    }
}
