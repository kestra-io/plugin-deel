package io.kestra.plugin.deel.documents;

import io.kestra.core.http.client.configurations.ProxyConfiguration;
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
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.event.Level;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.SocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;
import static org.junit.jupiter.api.Assertions.assertThrows;

// Runs with the default strict fetch checks; the other download tests relax them.
class DocumentsDownloadStrictTest extends AbstractDeelTest {

    private static final String SIGNATURE = "X-Signature=secret-sig";

    @Inject
    @Named(QueueFactoryInterface.WORKERTASKLOG_NAMED)
    private QueueInterface<LogEntry> logQueue;

    private final ProxySelector originalSelector = ProxySelector.getDefault();

    @AfterEach
    void restoreProxySelector() {
        ProxySelector.setDefault(originalSelector);
    }

    private static ProxySelector selecting(Proxy... proxies) {
        return new ProxySelector() {
            @Override
            public List<Proxy> select(URI uri) {
                // The Deel API call goes to localhost through the core client, which also reads this selector.
                return "localhost".equals(uri.getHost()) ? List.of(Proxy.NO_PROXY) : List.of(proxies);
            }

            @Override
            public void connectFailed(URI uri, SocketAddress address, IOException failure) {
            }
        };
    }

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
        ProxySelector.setDefault(selecting(Proxy.NO_PROXY));
        var runContext = applicationContext.getBean(RunContextFactory.class).of();

        for (var host : new String[]{"127.0.0.1", "localhost", "169.254.169.254", "10.0.0.5", "192.168.1.10", "172.16.0.1", "0.0.0.0", "[::1]", "[fe80::1]", "[fc00::1]", "100.100.100.200", "[64:ff9b::a9fe:a9fe]"}) {
            stubFileUrl("https://" + host + ":" + embeddedServer.getPort() + "/mock/files/doc.pdf?" + SIGNATURE);

            var e = assertThrows(IllegalStateException.class, () -> task().build().run(runContext), host);

            assertThat(host, e.getMessage(), is(PublicAddressDnsResolver.REFUSED_MESSAGE));
            assertThat(host, MockDeelController.binaryRequested, is(false));
        }
    }

    @Test
    void withProxyHttpUrlIsRefusedAndHttpsUrlIsSentToTheProxy() throws Exception {
        try (var proxy = new ConnectRecordingProxy("""
            {"data": {"url": "https://files.example.test/signed/doc.pdf?%s"}}
            """.formatted(SIGNATURE))) {
            var runContext = applicationContext.getBean(RunContextFactory.class).of();
            var withProxy = Download.builder()
                .apiToken(Property.ofValue("test-token"))
                .baseUrl(Property.ofValue("http://deel.example.test/rest"))
                .contractId(Property.ofValue("123E4567"))
                .documentId(Property.ofValue("123e4567-e89b-12d3-a456-426614174000"))
                .proxy(ProxyConfiguration.builder()
                    .type(Property.ofValue(Proxy.Type.HTTP))
                    .address(Property.ofValue("127.0.0.1"))
                    .port(Property.ofValue(proxy.port()))
                    .build())
                .build();

            var e = assertThrows(IllegalStateException.class, () -> withProxy.run(runContext));

            assertThat(e.getMessage(), not(containsString("not https")));
            assertThat(e.getMessage(), not(containsString("secret-sig")));
            assertThat(e.getMessage(), not(containsString("files.example.test")));
            assertThat(proxy.connectTargets(), contains("files.example.test:443"));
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

    @Test
    void jvmProxySelectedForTheUrlIsNotRefusedAsPrivateAddress() throws Exception {
        try (var proxy = new ConnectRecordingProxy("{}")) {
            var proxyAddress = InetSocketAddress.createUnresolved("localhost", proxy.port());
            ProxySelector.setDefault(selecting(new Proxy(Proxy.Type.HTTP, proxyAddress)));
            stubFileUrl("https://files.example.test/signed/doc.pdf?" + SIGNATURE);
            var runContext = applicationContext.getBean(RunContextFactory.class).of();

            var e = assertThrows(IllegalStateException.class, () -> task().build().run(runContext));

            assertThat(e.getMessage(), not(is(PublicAddressDnsResolver.REFUSED_MESSAGE)));
            assertThat(e.getMessage(), not(containsString("secret-sig")));
            assertThat(proxy.connectTargets(), contains("files.example.test:443"));
        }
    }

    @Test
    void socksOnlyOrDirectFirstSelectionStillRefusesPrivateHost() {
        var httpProxy = new Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved("localhost", 3128));
        var runContext = applicationContext.getBean(RunContextFactory.class).of();

        for (var selector : new ProxySelector[]{
            selecting(new Proxy(Proxy.Type.SOCKS, InetSocketAddress.createUnresolved("localhost", 1080))),
            selecting(Proxy.NO_PROXY, httpProxy)
        }) {
            ProxySelector.setDefault(selector);
            stubFileUrl("https://127.0.0.1:8443/mock/files/doc.pdf?" + SIGNATURE);

            var e = assertThrows(IllegalStateException.class, () -> task().build().run(runContext));

            assertThat(e.getMessage(), is(PublicAddressDnsResolver.REFUSED_MESSAGE));
            assertThat(MockDeelController.binaryRequested, is(false));
        }
    }
}
