package io.github.jaeseongs95.opermand.archchecks.fixtures.s3.app;

import java.nio.file.Files;
import java.nio.file.Path;
import org.springframework.transaction.annotation.Transactional;

/** Red fixture for A-TX-NO-FILE-IO (no direct file I/O inside a @Transactional service). */
public class TransactionalFileIoService {

    @Transactional
    public boolean checksDiskInTx(Path path) {
        return Files.exists(path);
    }
}
