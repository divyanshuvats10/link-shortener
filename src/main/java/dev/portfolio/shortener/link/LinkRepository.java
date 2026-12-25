package dev.portfolio.shortener.link;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;

public interface LinkRepository extends JpaRepository<Link, Long> {
    Optional<Link> findByCode(String code);

    boolean existsByCodeAndOwnerId(String code, Long ownerId);
}
