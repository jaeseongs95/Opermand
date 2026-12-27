package io.github.jaeseongs95.opermand.store.journal;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

import org.springframework.context.annotation.Import;

import io.github.jaeseongs95.opermand.app.attachment.AttachmentPrepConfiguration;
import io.github.jaeseongs95.opermand.store.StoreTest;
import io.github.jaeseongs95.opermand.store.attachment.AttachmentStoreConfiguration;

/** The storage slice with every adapter of the journal, the encrypted attachment store, and the helper beans they need. */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.TYPE)
@StoreTest
@Import({JournalTestBeans.class, AttachmentStoreConfiguration.class, AttachmentPrepConfiguration.class, JournalStoreConfiguration.class})
@interface JournalTest {
}
