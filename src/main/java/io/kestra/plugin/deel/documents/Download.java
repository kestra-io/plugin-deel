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
import java.net.ProxySelector;
import java.net.URI;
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
    description = "Download an HRX document for an EOR contract. The API returns a pre-signed URL; the file content is stored in Kestra storage. Requires the contracts:read and worker:read scopes."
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

    // A raw Apache client on purpose: the core HttpClient logs every request URI at DEBUG, which would
    // write the pre-signed URL signature to the task logs. No auth: the Deel token must never reach this host.
    // Errors never carry the URL or the response body, both can echo the signature.
    private void fetchDocument(RunContext runContext, String downloadUrl, Path target, AtomicReference<String> contentType) throws Exception {
        ProxySupport.validate(runContext, getProxy());

        URI uri;
        try {
            uri = URI.create(downloadUrl);
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("Deel returned an invalid document download URL");
        }

        try (var client = buildFileClient(runContext)) {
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
            throw new IllegalStateException("Failed to download or write the document (" + e.getClass().getSimpleName()
                + "): check network access to the document host and the proxy settings");
        }
    }

    private CloseableHttpClient buildFileClient(RunContext runContext) throws Exception {
        var connectionConfig = ConnectionConfig.custom()
            .setConnectTimeout(Timeout.ofSeconds(30))
            .setSocketTimeout(Timeout.ofSeconds(60))
            .build();

        var builder = HttpClients.custom()
            .setConnectionManager(PoolingHttpClientConnectionManagerBuilder.create()
                .setDefaultConnectionConfig(connectionConfig)
                .build())
            .setDefaultRequestConfig(RequestConfig.custom().setResponseTimeout(Timeout.ofSeconds(60)).build())
            .disableRedirectHandling()
            .disableContentCompression();

        var rAddress = getProxy() == null ? Optional.<String>empty()
            : runContext.render(getProxy().getAddress()).as(String.class).filter(v -> !v.isBlank());
        if (rAddress.isEmpty()) {
            return builder.setRoutePlanner(new SystemDefaultRoutePlanner(ProxySelector.getDefault())).build();
        }

        var rPort = runContext.render(getProxy().getPort()).as(Integer.class)
            .orElseThrow(() -> new IllegalArgumentException("proxy.port is required when proxy.address is set"));
        builder.setProxy(new HttpHost("http", rAddress.get(), rPort));

        var rUsername = runContext.render(getProxy().getUsername()).as(String.class).filter(v -> !v.isBlank());
        var rPassword = runContext.render(getProxy().getPassword()).as(String.class).filter(v -> !v.isBlank());
        if (rUsername.isPresent() && rPassword.isPresent()) {
            var credentials = new BasicCredentialsProvider();
            credentials.setCredentials(new AuthScope(rAddress.get(), rPort),
                new UsernamePasswordCredentials(rUsername.get(), rPassword.get().toCharArray()));
            builder.setDefaultCredentialsProvider(credentials);
        }
        return builder.build();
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