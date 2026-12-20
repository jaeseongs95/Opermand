package io.github.jaeseongs95.opermand.archchecks.fixtures.di.app;

import org.springframework.beans.factory.annotation.Autowired;

public class BadAutowiredCtorInApp {
    @Autowired
    public BadAutowiredCtorInApp() {
    }
}
