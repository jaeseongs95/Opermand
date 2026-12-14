package io.github.jaeseongs95.opermand.web.admin;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URLEncoder;
import java.nio.channels.Channels;
import java.nio.charset.StandardCharsets;
import java.util.Objects;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.InputStreamResource;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import io.github.jaeseongs95.opermand.app.artifact.ArtifactDestination;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactRecord;
import io.github.jaeseongs95.opermand.app.file.DirectTransferService;
import io.github.jaeseongs95.opermand.domain.error.ArtifactErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.domain.id.OperationId;
import io.github.jaeseongs95.opermand.web.presentation.AdminApiException;
import io.github.jaeseongs95.opermand.web.security.UiTicketSigner;
import io.github.jaeseongs95.opermand.web.security.WebLayerErrorCode;

/**
 * Capability download endpoints ({@code GET} and {@code HEAD /downloads/{id}/{nonce}?ticket=...},
 * {@code auth30: download-capability},,).
 *
 * <p>{@code HEAD} verifies the signed ticket without consuming it; {@code GET} claims and consumes the ticket once
 * and streams verified bytes with {@code no-store}, {@code no-referrer}, {@code nosniff}, and RFC 5987
 * {@code Content-Disposition}.
 */
@RestController
public class DownloadCapabilityController {

    private static final Logger LOG = LoggerFactory.getLogger(DownloadCapabilityController.class);
    private final DirectTransferService directTransfer;
    private final UiTicketSigner ticketSigner;

    public DownloadCapabilityController(DirectTransferService directTransfer, UiTicketSigner ticketSigner) {
        this.directTransfer = Objects.requireNonNull(directTransfer, "directTransfer");
        this.ticketSigner = Objects.requireNonNull(ticketSigner, "ticketSigner");
    }

    @GetMapping("/downloads/{id:[a-f0-9]{48}}/{nonce:[a-f0-9]{32}}")
    public ResponseEntity<Resource> downloadGet(
        @PathVariable("id") String id,
        @PathVariable("nonce") String nonce,
        @RequestParam(name = "ticket", required = false) String ticket
    ) {
        DirectTransferService.VerifiedDownload verified = openAndVerify(id, nonce, ticket, true);
        try {
            HttpHeaders headers = downloadHeaders(verified.artifact());
            InputStream stream = new FilterInputStream(Channels.newInputStream(verified.payload().channel())) {
                @Override
                public void close() throws IOException {
                    try {
                        super.close();
                    } finally {
                        verified.close();
                    }
                }
            };
            return ResponseEntity.ok().headers(headers).body(new InputStreamResource(stream));
        } catch (RuntimeException | Error ex) {
            closeQuietly(verified, ex);
            throw ex;
        }
    }

    @RequestMapping(path = "/downloads/{id:[a-f0-9]{48}}/{nonce:[a-f0-9]{32}}", method = RequestMethod.HEAD)
    public ResponseEntity<Void> downloadHead(
        @PathVariable("id") String id,
        @PathVariable("nonce") String nonce,
        @RequestParam(name = "ticket", required = false) String ticket
    ) {
        try (DirectTransferService.VerifiedDownload verified = openAndVerify(id, nonce, ticket, false)) {
            return ResponseEntity.ok().headers(downloadHeaders(verified.artifact())).build();
        } catch (IOException ex) {
            throw new RequestRefusedException(ArtifactErrorCode.ARTIFACT_READ_UNAVAILABLE, ex);
        }
    }

    private DirectTransferService.VerifiedDownload openAndVerify(String id, String nonce, String ticket, boolean consume) {
        if (!ticketSigner.isValidUnexpiredDownloadTicketFormat(ticket)) {
            throw new AdminApiException(HttpStatus.FORBIDDEN, WebLayerErrorCode.FORBIDDEN.name());
        }
        try {
            return directTransfer.requireVerifiedDownload(new OperationId(id), (artifact, sha256) -> {
                if (!(artifact.spec().destination() instanceof ArtifactDestination.Assigned assigned)) {
                    throw new AdminApiException(HttpStatus.FORBIDDEN, WebLayerErrorCode.FORBIDDEN.name());
                }
                boolean valid = ticketSigner.verifyDownloadTicket(
                    ticket,
                    artifact.id().value(),
                    sha256.hex(),
                    nonce,
                    assigned.targetId().value(),
                    assigned.targetRevision().hex(),
                    consume
                );
                if (!valid) {
                    throw new AdminApiException(HttpStatus.FORBIDDEN, WebLayerErrorCode.FORBIDDEN.name());
                }
                return true;
            });
        } catch (RequestRefusedException | IllegalArgumentException ex) {
            throw new AdminApiException(HttpStatus.FORBIDDEN, WebLayerErrorCode.FORBIDDEN.name(), ex);
        }
    }

    private static HttpHeaders downloadHeaders(ArtifactRecord artifact) {
        String encodedFileName = URLEncoder.encode(artifact.spec().fileName().value(), StandardCharsets.UTF_8)
            .replace("+", "%20");
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_OCTET_STREAM);
        headers.setContentLength(artifact.spec().sizeBytes());
        headers.set(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"download.bin\"; filename*=UTF-8''" + encodedFileName);
        headers.set(HttpHeaders.CACHE_CONTROL, "no-store");
        headers.set("Referrer-Policy", "no-referrer");
        headers.set("X-Content-Type-Options", "nosniff");
        return headers;
    }

    private static void closeQuietly(DirectTransferService.VerifiedDownload verified, Throwable primary) {
        try {
            verified.close();
        } catch (IOException ex) {
            primary.addSuppressed(ex);
            LOG.debug("Best-effort close of verified download stream failed", ex);
        }
    }
}
