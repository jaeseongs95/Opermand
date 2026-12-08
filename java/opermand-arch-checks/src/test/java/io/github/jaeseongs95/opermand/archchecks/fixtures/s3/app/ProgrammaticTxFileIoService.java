package io.github.jaeseongs95.opermand.archchecks.fixtures.s3.app;

import java.nio.file.Files;
import java.nio.file.Path;
import org.springframework.transaction.support.TransactionOperations;

/** Red fixture for A-TX-NO-FILE-IO: direct file I/O inside programmatic TransactionOperations callback. */
public class ProgrammaticTxFileIoService {

    public Boolean checksDiskInProgrammaticTx(TransactionOperations tx, Path path) {
        return tx.execute(status -> Files.exists(path));
    }
}
