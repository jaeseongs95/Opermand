package io.github.jaeseongs95.opermand.testing;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Declares the Veridger {@code TEST_CASE_KIND} code (for example {@code UNIT}, {@code INT},
 * {@code SEC}, {@code UI}, {@code CLI}, {@code MIG}, or {@code E2E}) for the test methods in the
 * annotated test class.
 */
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.TYPE)
public @interface VeridgerKind {

    /** Active {@code TEST_CASE_KIND} code in uppercase. */
    String value();
}
