package dev.portfolio.shortener.link;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Instant;

@Entity
@Table(name = "links")
public class Link {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, unique = true, length = 16)
    private String code;

    @Column(name = "target_url", nullable = false, length = 2048)
    private String targetUrl;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt = Instant.now();

    /** Account that created the link; null for links made before accounts existed. */
    @Column(name = "owner_id")
    private Long ownerId;

    protected Link() {
    }

    public Link(String code, String targetUrl, Long ownerId) {
        this.code = code;
        this.targetUrl = targetUrl;
        this.ownerId = ownerId;
    }

    public Long getId() { return id; }
    public String getCode() { return code; }
    public String getTargetUrl() { return targetUrl; }
    public Instant getCreatedAt() { return createdAt; }
    public Long getOwnerId() { return ownerId; }
}
