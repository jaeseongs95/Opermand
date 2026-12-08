package io.github.jaeseongs95.opermand.archchecks.fixtures.s3.app;

import org.springframework.beans.factory.SmartInitializingSingleton;

/** Red fixture for A-STARTUP-SEQUENCE: implements SmartInitializingSingleton outside StartupSequence. */
public class ExtraSingletonInit implements SmartInitializingSingleton {

    @Override
    public void afterSingletonsInstantiated() {
        // Intentional violation fixture.
    }
}
