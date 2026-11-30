package io.github.jaeseongs95.opermand.app.i18n;

import org.springframework.context.MessageSource;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Standalone {@link MessageSource} and {@link PortalMessages} configuration for localized portal messages
 * ({@code SSH_PORTAL-D-0065}).
 */
@Configuration(proxyBeanMethods = false)
public class MessagesConfiguration {

    @Bean(name = "messageSource")
    public MessageSource portalMessageSource() {
        return PortalMessages.defaultMessageSource();
    }

    @Bean
    public PortalMessages portalMessages(MessageSource messageSource) {
        return new PortalMessages(messageSource);
    }
}
