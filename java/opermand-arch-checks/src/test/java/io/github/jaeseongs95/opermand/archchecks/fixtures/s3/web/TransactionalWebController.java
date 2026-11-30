package io.github.jaeseongs95.opermand.archchecks.fixtures.s3.web;

import org.springframework.transaction.annotation.Transactional;

/** Red fixture for A-TX-BOUNDARY across non-service modules (opermand-web). */
@Transactional
public class TransactionalWebController {

    public void handle() {
    }
}
