package io.github.jaeseongs95.opermand.archchecks.fixtures.s3.app.lifecycle;

import org.springframework.beans.factory.SmartInitializingSingleton;

/** Clean fixture for A-STARTUP-SEQUENCE: single StartupSequence entry point. */
public class StartupSequence implements SmartInitializingSingleton {

    @Override
    public void afterSingletonsInstantiated() {
        // Allowed single SmartInitializingSingleton in app.lifecycle.StartupSequence.
    }
}
