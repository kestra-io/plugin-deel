package io.kestra.plugin.deel.documents;

import com.fasterxml.jackson.core.type.TypeReference;
import io.kestra.core.http.HttpRequest;
import io.kestra.core.http.client.HttpClient;
import io.kestra.core.http.client.HttpClientException;
import io.kestra.core.http.client.HttpClientResponseException;
import io.kestra.core.http.client.configurations.HttpConfiguration;
import io.kestra.core.http.client.configurations.TimeoutConfiguration;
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
import org.slf4j.Logger;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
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

            String fileExtension = extensionForContentType(contentType.get());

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

    // No auth on this client: the pre-signed URL targets another host and must never see the Deel token.
    // Errors never carry the URL or the response body, both can echo the signature.
    private void fetchDocument(RunContext runContext, String downloadUrl, Path target, AtomicReference<String> contentType) throws Exception {
        ProxySupport.validate(runContext, getProxy());

        var configuration = HttpConfiguration.builder()
            .proxy(getProxy())
            .timeout(TimeoutConfiguration.builder()
                .connectTimeout(Property.ofValue(Duration.ofSeconds(30)))
                .readIdleTimeout(Property.ofValue(Duration.ofSeconds(60)))
                .build())
            .build();

        var request = HttpRequest.builder()
            .method("GET")
            .uri(URI.create(downloadUrl))
            .build();

        try (var client = new HttpClient(runContext, configuration)) {
            client.request(request, response -> {
                var body = response.getBody();
                if (body == null) {
                    throw new IllegalStateException("Document download returned an empty response");
                }
                contentType.set(response.getHeaders().firstValue("Content-Type").orElse(null));
                try (body) {
                    Files.copy(body, target, StandardCopyOption.REPLACE_EXISTING);
                } catch (IOException e) {
                    throw new UncheckedIOException("Failed to download or write the document (" + e.getCause().getClass().getSimpleName() + ")", e);
                }
            });
        } catch (HttpClientResponseException e) {
            var status = e.getResponse() != null && e.getResponse().getStatus() != null ? e.getResponse().getStatus().getCode() : 0;
            throw new IllegalStateException("Document download failed with HTTP " + status
                + (status == 407 ? ". " + ProxySupport.PROXY_AUTH_FAILED_MESSAGE : ""));
        } catch (HttpClientException e) {
            var cause = e.getCause() != null ? e.getCause() : e;
            throw new IllegalStateException("Document download failed (" + cause.getClass().getSimpleName()
                + "): check network access to the document host and the proxy settings");
        }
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