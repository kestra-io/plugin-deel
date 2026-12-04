package io.kestra.plugin.deel.documents;

import com.fasterxml.jackson.core.type.TypeReference;
import io.kestra.core.models.annotations.Example;
import io.kestra.core.models.annotations.Plugin;
import io.kestra.core.models.annotations.PluginProperty;
import io.kestra.core.models.property.Property;
import jakarta.validation.constraints.NotNull;
import io.kestra.core.models.tasks.RunnableTask;
import io.kestra.core.runners.RunContext;
import io.kestra.plugin.deel.connection.AbstractDeelConnection;
import io.kestra.plugin.deel.connection.ProxySupport;
import io.kestra.plugin.deel.model.HrxDownloadResponse;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.experimental.SuperBuilder;
import org.apache.hc.client5.http.auth.AuthScope;
import org.apache.hc.client5.http.auth.UsernamePasswordCredentials;
import org.apache.hc.client5.http.classic.methods.HttpGet;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.auth.BasicCredentialsProvider;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.client5.http.impl.routing.SystemDefaultRoutePlanner;
import org.apache.hc.core5.http.HttpHost;
import org.apache.hc.core5.util.Timeout;
import org.slf4j.Logger;

import java.io.File;
import java.io.IOException;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

@SuperBuilder
@Getter
@NoArgsConstructor
@Schema(
    title = "Download EOR Contract Document",
    description = "Download an HRX document for an EOR contract. The API returns a pre-signed URL; the file content is stored in Kestra storage. The pre-signed URL must be https and, without a proxy, must not resolve to a private or local address. Requires the contracts:read and worker:read scopes."
)
@Plugin(
    examples = {
        @Example(
            title = "Download a contract document",
            full = true,
            code = """
                id: download_document
                namespace: company.team
                tasks:
                  - id: download_document
                    type: io.kestra.plugin.deel.documents.Download
                    apiToken: "{{ secret('DEEL_API_TOKEN') }}"
                    contractId: "123E4567"
                    documentId: "123e4567-e89b-12d3-a456-426614174000"
                """
        ),
        @Example(
            title = "Download a contract document through an authenticated HTTP proxy",
            full = true,
            code = """
                id: download_document_proxy
                namespace: company.team
                tasks:
                  - id: download_document
                    type: io.kestra.plugin.deel.documents.Download
                    apiToken: "{{ secret('DEEL_API_TOKEN') }}"
                    contractId: "123E4567"
                    documentId: "123e4567-e89b-12d3-a456-426614174000"
                    proxy:
                      type: HTTP
                      address: proxy.example.com
                      port: 3128
                      username: deel-proxy
                      password: "{{ secret('PROXY_PASSWORD') }}"
                """
        )
    }
)
public class Download extends AbstractDeelConnection implements RunnableTask<Download.Output> {

    @Schema(
        title = "Contract ID",
        description = "The unique identifier of the EOR employee contract."
    )
    @PluginProperty(group = "main")
    @NotNull
    private Property<String> contractId;

    @Schema(
        title = "Document ID",
        description = "The unique identifier of the document to download."
    )
    @PluginProperty(group = "main")
    @NotNull
    private Property<String> documentId;

    // Static, package-private and not a property: tests can relax the https and address checks, a flow cannot.
    static volatile boolean fetchChecksRelaxedForTests = false;

    private static final TypeReference<HrxDownloadResponse> DOWNLOAD_TYPE_REF = new TypeReference<>() {};

    @Override
    public Output run(RunContext runContext) throws Exception {
        Logger logger = runContext.logger();

        String rContractId = runContext.render(this.contractId).as(String.class).orElseThrow(() -> new IllegalArgumentException("contractId is required"));
        String rDocumentId = runContext.render(this.documentId).as(String.class).orElseThrow(() -> new IllegalArgumentException("documentId is required"));

        HrxDownloadResponse response = request(
            runContext,
            "/eor/contracts/" + rContractId + "/hrx-documents/" + rDocumentId,
            "GET",
            new java.util.HashMap<String, Object>(),
            DOWNLOAD_TYPE_REF
        );

        if (response == null || response.getData() == null || response.getData().getUrl() == null) {
            throw new IllegalStateException("Download URL not found for document: " + rDocumentId);
        }

        String downloadUrl = response.getData().getUrl();
        logger.debug("Downloading document {} for contract {}", rDocumentId, rContractId);

        String baseName = "contract-" + rDocumentId.replace("-", "");
        baseName = baseName.substring(0, Math.min(baseName.length(), 16));

        File stagingFile = runContext.workingDir().createTempFile(".tmp").toFile();
        Path stagingPath = stagingFile.toPath();

        try {
            var contentType = new AtomicReference<String>();
            fetchDocument(runContext, downloadUrl, stagingPath, contentType);

            var fileExtension = extensionForContentType(contentType.get());

            File tempFile = stagingFile;
            if (!stagingFile.getName().endsWith("." + fileExtension)) {
                File renamed = new File(stagingFile.getParentFile(), baseName + "." + fileExtension);
                Files.move(stagingPath, renamed.toPath(), StandardCopyOption.REPLACE_EXISTING);
                tempFile = renamed;
            }

            long size = tempFile.length();
            URI uri = runContext.storage().putFile(tempFile);

            return Output.builder()
                .uri(uri)
                .contractId(rContractId)
                .documentId(rDocumentId)
                .size(size)
                .build();
        } catch (Exception e) {
            if (stagingFile.exists()) {
                stagingFile.delete();
            }
            throw e;
        }
    }

    // Raw Apache client on purpose: the core HttpClient logs request URIs at DEBUG, leaking the signature.
    private void fetchDocument(RunContext runContext, String downloadUrl, Path target, AtomicReference<String> contentType) throws Exception {
        ProxySupport.validate(runContext, getProxy());

        URI uri;
        try {
            uri = URI.create(downloadUrl);
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("Deel returned an invalid document download URL");
        }
        if (!fetchChecksRelaxedForTests && !"https".equalsIgnoreCase(uri.getScheme())) {
            throw new IllegalStateException("Deel returned a document download URL that is not https; refusing to download it");
        }

        try (var client = buildFileClient(runContext, uri)) {
            client.execute(new HttpGet(uri), response -> {
                var status = response.getCode();
                if (status < 200 || status >= 300) {
                    throw new IllegalStateException("Document download failed with HTTP " + status
                        + (status == 407 ? ". " + ProxySupport.PROXY_AUTH_FAILED_MESSAGE : ""));
                }
                var entity = response.getEntity();
                if (entity == null) {
                    throw new IllegalStateException("Document download returned an empty response");
                }
                var header = response.getFirstHeader("Content-Type");
                contentType.set(header != null ? header.getValue() : null);
                try (var body = entity.getContent()) {
                    Files.copy(body, target, StandardCopyOption.REPLACE_EXISTING);
                }
                return null;
            });
        } catch (IOException e) {
            for (Throwable t = e; t != null; t = t.getCause()) {
                if (t instanceof PublicAddressDnsResolver.PrivateAddressException) {
                    throw new IllegalStateException(PublicAddressDnsResolver.REFUSED_MESSAGE);
                }
            }
            throw new IllegalStateException("Failed to download or write the document (" + e.getClass().getSimpleName()
                + "): check network access to the document host and the proxy settings");
        }
    }

    private CloseableHttpClient buildFileClient(RunContext runContext, URI uri) throws Exception {
        var connectionConfig = ConnectionConfig.custom()
            .setConnectTimeout(Timeout.ofSeconds(30))
            .setSocketTimeout(Timeout.ofSeconds(60))
            .build();

        var rAddress = getProxy() == null ? Optional.<String>empty()
            : runContext.render(getProxy().getAddress()).as(String.class).filter(v -> !v.isBlank());
        var rPort = rAddress.isEmpty() ? Optional.<Integer>empty() : Optional.of(runContext.render(getProxy().getPort()).as(Integer.class)
            .orElseThrow(() -> new IllegalArgumentException("proxy.port is required when proxy.address is set")));

        var selector = ProxySelector.getDefault();
        var viaProxy = rAddress.isPresent() || (!fetchChecksRelaxedForTests && jvmSelectsProxy(selector, uri));

        var connectionManager = PoolingHttpClientConnectionManagerBuilder.create()
            .setDefaultConnectionConfig(connectionConfig);
        // A proxy resolves the target itself and is usually a private address, so only direct routes are checked.
        if (!viaProxy && !fetchChecksRelaxedForTests) {
            connectionManager.setDnsResolver(new PublicAddressDnsResolver());
        }

        var builder = HttpClients.custom()
            .setConnectionManager(connectionManager.build())
            .setDefaultRequestConfig(RequestConfig.custom().setResponseTimeout(Timeout.ofSeconds(60)).build())
            .disableRedirectHandling()
            .disableContentCompression();

        if (rAddress.isEmpty()) {
            return builder.setRoutePlanner(new SystemDefaultRoutePlanner(selector)).build();
        }

        builder.setProxy(new HttpHost("http", rAddress.get(), rPort.get()));

        var rUsername = runContext.render(getProxy().getUsername()).as(String.class).filter(v -> !v.isBlank());
        var rPassword = runContext.render(getProxy().getPassword()).as(String.class).filter(v -> !v.isBlank());
        if (rUsername.isPresent() && rPassword.isPresent()) {
            var credentials = new BasicCredentialsProvider();
            credentials.setCredentials(new AuthScope(rAddress.get(), rPort.get()),
                new UsernamePasswordCredentials(rUsername.get(), rPassword.get().toCharArray()));
            builder.setDefaultCredentialsProvider(credentials);
        }
        return builder.build();
    }

    // Mirrors SystemDefaultRoutePlanner: it asks about scheme://host:port (default port added), takes the first
    // DIRECT or HTTP entry, skips SOCKS, and goes direct when nothing is left.
    private static boolean jvmSelectsProxy(ProxySelector selector, URI uri) {
        if (selector == null) {
            return false;
        }
        var port = uri.getPort() != -1 ? uri.getPort() : "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
        URI origin;
        try {
            origin = new URI(uri.getScheme(), null, uri.getHost(), port, null, null, null);
        } catch (URISyntaxException e) {
            origin = uri;
        }
        var selected = selector.select(origin);
        return selected != null && selected.stream()
            .filter(proxy -> proxy.type() != Proxy.Type.SOCKS)
            .findFirst()
            .map(proxy -> proxy.type() == Proxy.Type.HTTP)
            .orElse(false);
    }

    static String extensionForContentType(String contentType) {
        if (contentType == null) {
            return "bin";
        }
        String mime = contentType.split(";")[0].trim().toLowerCase();
        return switch (mime) {
            case "application/pdf" -> "pdf";
            case "application/json" -> "json";
            case "text/csv" -> "csv";
            case "text/plain" -> "txt";
            case "application/xml", "text/xml" -> "xml";
            case "application/zip" -> "zip";
            case "image/png" -> "png";
            case "image/jpeg" -> "jpg";
            default -> "bin";
        };
    }

    @Builder
    @Getter
    public static class Output implements io.kestra.core.models.tasks.Output {

        @Schema(
            title = "Stored document URI",
            description = "Kestra internal storage path to the downloaded file."
        )
        private URI uri;

        @Schema(
            title = "Contract ID",
            description = "The EOR contract the document belongs to."
        )
        private String contractId;

        @Schema(
            title = "Document ID",
            description = "The downloaded document."
        )
        private String documentId;

        @Schema(
            title = "File size in bytes",
            description = "Size of the downloaded file."
        )
        private Long size;
    }
}