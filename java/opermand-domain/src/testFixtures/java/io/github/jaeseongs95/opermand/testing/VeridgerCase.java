package io.github.jaeseongs95.opermand.testing;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Links a test method to one or more server-issued Veridger test case numbers
 * ({@code <PROJECT_CODE>-TC-<KIND>-<NNNN>}).
 */
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.METHOD)
public @interface VeridgerCase {

    /** One or more Veridger test case numbers verified by this test method. */
    String[] value();
}
