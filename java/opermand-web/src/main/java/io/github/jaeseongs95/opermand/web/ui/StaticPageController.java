package io.github.jaeseongs95.opermand.web.ui;

import java.nio.charset.StandardCharsets;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import io.github.jaeseongs95.opermand.web.presentation.SourceOffer;

/**
 * Serves the static admin UI shell ({@code classpath:/static/index.html}), ES module entry point
 * ({@code classpath:/static/app.js}), and AGPL-3.0-or-later {@link SourceOffer} metadata with zero server-side HTML
 * templating.
 */
@RestController
public class StaticPageController {

    private static final MediaType TEXT_HTML_UTF8 = new MediaType(MediaType.TEXT_HTML, StandardCharsets.UTF_8);
    private static final MediaType TEXT_JAVASCRIPT_UTF8 = new MediaType("text", "javascript", StandardCharsets.UTF_8);
    private static final MediaType IMAGE_X_ICON = new MediaType("image", "x-icon");
    private static final String SHELL_CSP =
        "default-src 'none'; script-src 'self'; style-src 'self'; img-src 'self' data:; "
            + "connect-src 'self'; base-uri 'none'; form-action 'self'; frame-ancestors 'none'";

    private final Resource indexHtml = new ClassPathResource("static/index.html");
    private final Resource appJs = new ClassPathResource("static/app.js");
    private final Resource faviconIco = new ClassPathResource("static/favicon.ico");
    private final SourceOffer sourceOffer;

    public StaticPageController() {
        this((SourceOffer) null);
    }

    @Autowired
    public StaticPageController(ObjectProvider<SourceOffer> sourceOfferProvider) {
        this(sourceOfferProvider != null ? sourceOfferProvider.getIfAvailable() : null);
    }

    public StaticPageController(SourceOffer sourceOffer) {
        this.sourceOffer = sourceOffer != null ? sourceOffer : SourceOffer.resolve(null, null);
    }

    @GetMapping({
        "/",
        "/settings",
        "/bridge",
        "/updates",
        "/preferences",
        "/servers",
        "/history",
        "/devices",
        "/sessions",
        "/reconciliation",
        "/oauth",
        "/login",
        "/signed-out"
    })
    public ResponseEntity<Resource> shell() {
        return ResponseEntity.ok()
            .contentType(TEXT_HTML_UTF8)
            .headers(shellHeaders())
            .body(indexHtml);
    }

    @GetMapping("/favicon.ico")
    public ResponseEntity<Resource> favicon() {
        return ResponseEntity.ok()
            .contentType(IMAGE_X_ICON)
            .headers(assetHeaders())
            .body(faviconIco);
    }

    @GetMapping("/app.js")
    public ResponseEntity<Resource> appScript() {
        return ResponseEntity.ok()
            .contentType(TEXT_JAVASCRIPT_UTF8)
            .headers(assetHeaders())
            .body(appJs);
    }

    @GetMapping("/api/source-offer")
    public SourceOffer sourceOffer() {
        return sourceOffer;
    }

    private static HttpHeaders shellHeaders() {
        HttpHeaders headers = assetHeaders();
        headers.set("Content-Security-Policy", SHELL_CSP);
        return headers;
    }

    private static HttpHeaders assetHeaders() {
        HttpHeaders headers = new HttpHeaders();
        headers.setCacheControl("no-store");
        headers.set("X-Content-Type-Options", "nosniff");
        headers.set("Referrer-Policy", "no-referrer");
        headers.set("Content-Security-Policy", "default-src 'none'; frame-ancestors 'none'");
        return headers;
    }
}
