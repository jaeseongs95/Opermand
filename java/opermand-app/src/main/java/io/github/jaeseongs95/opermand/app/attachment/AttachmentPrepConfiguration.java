package io.github.jaeseongs95.opermand.app.attachment;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import tools.jackson.databind.json.JsonMapper;

/**
 * Explicit bean registration for {@link OperationAttachmentPreparer} without {@code AttachmentReaper},
 * so migration contexts can prepare encrypted attachments without scheduling background cleanup.
 */
@Configuration(proxyBeanMethods = false)
public class AttachmentPrepConfiguration {

    @Bean
    public OperationAttachmentPreparer operationAttachmentPreparer(AttachmentStore store, JsonMapper mapper) {
        return new OperationAttachmentPreparer(store, mapper);
    }
}
