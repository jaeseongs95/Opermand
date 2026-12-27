package io.github.jaeseongs95.opermand.archchecks.fixtures.diext;

import org.springframework.beans.factory.annotation.Autowired;

public abstract class BaseWithAutowiredField {
    @Autowired
    private Object injected;

    public Object injected() {
        return injected;
    }
}
