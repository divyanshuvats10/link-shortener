package dev.portfolio.shortener.link;

import dev.portfolio.shortener.click.ClickEventPublisher;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;
import java.security.Principal;

@RestController
public class LinkController {

    private final LinkService linkService;
    private final ClickEventPublisher clickEvents;
    private final String baseUrl;

    public LinkController(LinkService linkService,
                          ClickEventPublisher clickEvents,
                          @Value("${app.base-url}") String baseUrl) {
        this.linkService = linkService;
        this.clickEvents = clickEvents;
        this.baseUrl = baseUrl;
    }

    public record CreateLinkRequest(
            @NotBlank @Size(max = 2048) @Pattern(regexp = "^https?://.+", message = "must be an http(s) URL") String url) {
    }

    public record CreateLinkResponse(String code, String shortUrl, String targetUrl) {
    }

    @PostMapping("/api/links")
    public ResponseEntity<CreateLinkResponse> create(@Valid @RequestBody CreateLinkRequest request, Principal principal) {
        Link link = linkService.create(request.url(), Long.valueOf(principal.getName()));
        String shortUrl = baseUrl + "/" + link.getCode();
        return ResponseEntity.created(URI.create(shortUrl))
                .body(new CreateLinkResponse(link.getCode(), shortUrl, link.getTargetUrl()));
    }

    @GetMapping("/{code:[0-9A-Za-z]{7}}")
    public ResponseEntity<Void> redirect(@PathVariable String code, HttpServletRequest request) {
        return linkService.resolve(code)
                .map(target -> {
                    clickEvents.publish(code, request.getHeader(HttpHeaders.REFERER), request.getHeader(HttpHeaders.USER_AGENT));
                    return ResponseEntity.status(HttpStatus.FOUND).location(URI.create(target)).<Void>build();
                })
                .orElseGet(() -> ResponseEntity.notFound().build());
    }
}
