package io.github.jaeseongs95.opermand.web.security;

import io.github.jaeseongs95.opermand.domain.auth.AdminAuthMode;

import org.springframework.security.config.annotation.web.builders.HttpSecurity;

/**
 * Pluggable admin browser authentication strategy selected by {@link AdminAuthMode} from {@code List<AdminAuthMethod>}
 * without {@code if}/{@code switch} branching in shared security configuration (stage 4 design A.3).
 */
public interface AdminAuthMethod {

    AdminAuthMode mode();

    void configure(HttpSecurity http) throws Exception;
}
