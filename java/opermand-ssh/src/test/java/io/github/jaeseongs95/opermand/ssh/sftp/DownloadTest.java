package io.github.jaeseongs95.opermand.ssh.sftp;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.github.jaeseongs95.opermand.app.remote.CancelSource;
import io.github.jaeseongs95.opermand.app.remote.DownloadRequest;
import io.github.jaeseongs95.opermand.app.remote.DownloadResult;
import io.github.jaeseongs95.opermand.app.remote.FileDiagnostic;
import io.github.jaeseongs95.opermand.app.remote.PathPolicyDecision;
import io.github.jaeseongs95.opermand.app.remote.PayloadSink;
import io.github.jaeseongs95.opermand.app.remote.SinkResult;
import io.github.jaeseongs95.opermand.app.remote.TransferFailureCause;
import io.github.jaeseongs95.opermand.app.remote.TransferLimits;
import io.github.jaeseongs95.opermand.domain.error.TransferErrorCode;
import io.github.jaeseongs95.opermand.domain.operation.CompletionEvidence;
import io.github.jaeseongs95.opermand.ssh.testkit.SftpFault;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.channels.ClosedChannelException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.List;
import java.util.function.UnaryOperator;
import org.apache.sshd.client.session.ClientSession;
import org.apache.sshd.sftp.client.SftpClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;
import org.springframework.util.unit.DataSize;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

/**
 * The download over the embedded SFTP server (S3-SF-06 to S3-SF-09, S3-SF-14): a download only reads, and a failed read is a failure with its reason,
 * never an unknown outcome. Each test also says what the server's directory holds afterward: a download creates nothing there.
 */
@VeridgerKind("INT")
@Timeout(120)
@org.junit.jupiter.api.parallel.ResourceLock("logback")
class DownloadTest {

    @TempDir
    Path root;

    private Logger downloaderLog;
    private ListAppender<ILoggingEvent> appender;
    private Logger transferLog;
    private ListAppender<ILoggingEvent> transferAppender;

    @BeforeEach
    void listenToTheDownloader() {
        downloaderLog = (Logger) LoggerFactory.getLogger(SftpDownloader.class);
        appender = new ListAppender<>();
        appender.start();
        downloaderLog.addAppender(appender);
        transferLog = (Logger) LoggerFactory.getLogger(MinaRemoteFileTransfer.class);
        transferAppender = new ListAppender<>();
        transferAppender.start();
        transferLog.addAppender(transferAppender);
    }

    @AfterEach
    void closeBed() {
        downloaderLog.detachAppender(appender);
        appender.stop();
        transferLog.detachAppender(transferAppender);
        transferAppender.stop();
    }

    private TransferBed start() throws IOException {
        return TransferBed.start(root, true);
    }

    private static byte[] pattern(int length) {
        byte[] bytes = new byte[length];
        for (int index = 0; index < length; index++) {
            bytes[index] = (byte) (index * 17 + 3);
        }
        return bytes;
    }

    private long entriesInRoot() throws IOException {
        try (var files = Files.list(root)) {
            return files.count();
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0890")
    @Test
    @DisplayName("S3-SF-06 A-159 a file of 850 bytes is fetched: the size and the digest are those of the bytes, the sink holds them, and the evidence is a verified read")
    void smallFile() throws IOException {
        try (TransferBed testBed = start()) {
            byte[] content = pattern(850);
            Files.write(root.resolve("small.bin"), content);
            TransferBed.Collecting sink = new TransferBed.Collecting();

            DownloadResult result = testBed.transfer().download(testBed.download("/small.bin"), sink, testBed.control());

            assertThat(result).isInstanceOf(DownloadResult.Fetched.class);
            DownloadResult.Fetched fetched = (DownloadResult.Fetched) result;
            assertThat(fetched.size()).isEqualTo(850);
            assertThat(fetched.sha256()).isEqualTo(testBed.sha256(content));
            assertThat(fetched.evidence()).isEqualTo(new CompletionEvidence.FileRead(true));
            assertThat(sink.bytes()).isEqualTo(content);
            assertThat(entriesInRoot()).as("a download creates nothing on the target").isEqualTo(1);
            assertThat(testBed.sessions().leases()).isEqualTo(1);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0891")
    @Test
    @DisplayName("(adapter half): the size the target announced is told to the sink once, before the first block; a file that is too large announces nothing; a sink that cannot take the size ends the read before a byte")
    void announcesTheSizeBeforeTheFirstBlock() throws IOException {
        try (TransferBed testBed = start()) {
            Files.write(root.resolve("small.bin"), pattern(850));
            Files.write(root.resolve("empty.bin"), new byte[0]);
            Files.write(root.resolve("over.bin"), pattern(2_048));
            TransferBed.Collecting small = new TransferBed.Collecting();
            TransferBed.Collecting empty = new TransferBed.Collecting();
            TransferBed.Collecting over = new TransferBed.Collecting();
            TransferLimits limit = new TransferLimits(TransferLimits.DEFAULT_DEADLINE, DataSize.ofBytes(1024));
            int[] blocksTaken = {0};
            PayloadSink refusing = new PayloadSink() {
                @Override
                public SinkResult expect(long totalBytes) {
                    return new SinkResult.Failed(new IllegalStateException("no room"));
                }

                @Override
                public SinkResult append(byte[] data) {
                    blocksTaken[0]++;
                    return new SinkResult.Accepted();
                }
            };

            testBed.transfer().download(testBed.download("/small.bin"), small, testBed.control());
            testBed.transfer().download(testBed.download("/empty.bin"), empty, testBed.control());
            DownloadResult tooLarge = testBed.transfer().download(testBed.download("/over.bin", limit), over, testBed.control());
            DownloadResult refused = testBed.transfer().download(testBed.download("/small.bin"), refusing, testBed.control());

            assertThat(small.announced()).isEqualTo(850);
            assertThat(small.announcements()).isEqualTo(1);
            assertThat(small.announcedBeforeTheFirstBlock()).isTrue();
            assertThat(empty.announced()).isZero();
            assertThat(tooLarge).isInstanceOf(DownloadResult.TooLarge.class);
            assertThat(over.announced()).as("a file that is too large is refused before the sink is asked").isEqualTo(-1L);
            assertThat(refused).isEqualTo(new DownloadResult.Failed(TransferFailureCause.LOCAL_IO_FAILED));
            assertThat(blocksTaken[0]).isZero();
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0892")
    @Test
    @DisplayName("S3-SF-06 an empty file and a file of several blocks are fetched whole")
    void emptyAndLargerFiles() throws IOException {
        try (TransferBed testBed = start()) {
            byte[] large = pattern(700_000);
            Files.write(root.resolve("empty.bin"), new byte[0]);
            Files.write(root.resolve("large.bin"), large);
            TransferBed.Collecting emptySink = new TransferBed.Collecting();
            TransferBed.Collecting largeSink = new TransferBed.Collecting();

            DownloadResult empty = testBed.transfer().download(testBed.download("/empty.bin"), emptySink, testBed.control());
            DownloadResult whole = testBed.transfer().download(testBed.download("/large.bin"), largeSink, testBed.control());

            assertThat(empty).isEqualTo(new DownloadResult.Fetched(0, testBed.sha256(new byte[0])));
            assertThat(whole).isEqualTo(new DownloadResult.Fetched(700_000, testBed.sha256(large)));
            assertThat(largeSink.bytes()).isEqualTo(large);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0893")
    @Test
    @DisplayName("S3-SF-07 a file exactly at the size limit is fetched; one byte more is TooLarge, found out before a byte is read")
    void sizeLimit() throws IOException {
        try (TransferBed testBed = start()) {
            Files.write(root.resolve("at.bin"), pattern(1024));
            Files.write(root.resolve("over.bin"), pattern(1025));
            TransferLimits limit = new TransferLimits(TransferLimits.DEFAULT_DEADLINE, DataSize.ofBytes(1024));
            TransferBed.Collecting overSink = new TransferBed.Collecting();

            DownloadResult at = testBed.transfer().download(testBed.download("/at.bin", limit), new TransferBed.Collecting(), testBed.control());
            DownloadResult over = testBed.transfer().download(testBed.download("/over.bin", limit), overSink, testBed.control());

            assertThat(at).isInstanceOf(DownloadResult.Fetched.class);
            assertThat(over).isEqualTo(new DownloadResult.TooLarge(1025, 1024));
            assertThat(overSink.bytes()).as("not a byte was read").isEmpty();
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0894")
    @Test
    @DisplayName("S3-SF-07 the contract's 64 MiB limit: one byte above it is TooLarge (a sparse file; only its size is asked)")
    void contractLimit() throws IOException {
        try (TransferBed testBed = start()) {
            long limit = 64L * 1024 * 1024;
            try (RandomAccessFile file = new RandomAccessFile(root.resolve("huge.bin").toFile(), "rw")) {
                file.setLength(limit + 1);
            }

            DownloadResult result = testBed.transfer().download(testBed.download("/huge.bin"), new TransferBed.Collecting(), testBed.control());

            assertThat(result).isEqualTo(new DownloadResult.TooLarge(limit + 1, limit));
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0895")
    @Test
    @DisplayName("S3-SF-08 a server that refuses the read is Refused(PERMISSION_DENIED): not a transport error, the session is kept")
    void permissionDenied() throws IOException {
        try (TransferBed testBed = start()) {
            Files.write(root.resolve("secret.bin"), pattern(850));
            testBed.server().injectSftpFault(SftpFault.of(SftpFault.Operation.OPEN_FOR_READ, "secret.bin", SftpFault.Failure.PERMISSION_DENIED));

            DownloadResult result = testBed.transfer().download(testBed.download("/secret.bin"), new TransferBed.Collecting(), testBed.control());

            assertThat(result).isEqualTo(new DownloadResult.Refused(TransferErrorCode.PERMISSION_DENIED, new FileDiagnostic.SftpStatus(3)));
            assertThat(testBed.sessions().discards()).as("a refusal is an answer: the connection is fine").isZero();
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0896")
    @Test
    @DisplayName("S3-SF-09 a connection that is cut while the file is read is Failed(TRANSPORT_LOST), the session is discarded and the read is not tried again")
    void connectionLostWhileReading() throws IOException {
        try (TransferBed testBed = start()) {
            Files.write(root.resolve("cut.bin"), pattern(1024 * 1024));
            testBed.server().injectSftpFault(SftpFault.of(SftpFault.Operation.OPEN_FOR_READ, "cut.bin", SftpFault.Failure.CONNECTION_DROPPED).afterBytes(100_000));

            DownloadResult result = testBed.transfer().download(testBed.download("/cut.bin"), new TransferBed.Collecting(), testBed.control());

            assertThat(result).isEqualTo(new DownloadResult.Failed(TransferFailureCause.TRANSPORT_LOST));
            assertThat(testBed.sessions().discards()).isEqualTo(1);
            assertThat(testBed.sessions().leases()).as("no automatic second read").isEqualTo(1);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0897")
    @Test
    @DisplayName("a file read to its last byte, with its size and SHA-256 right, is Fetched when closing the read stream then fails: a close error does not turn a verified read into TRANSPORT_LOST")
    void closeFailureAfterACompleteReadKeepsTheFetchedResult() throws IOException {
        try (TransferBed testBed = startWith(client -> new SftpDoubles().failingToCloseWhenReading(client, ".bin"))) {
            byte[] content = pattern(850);
            Files.write(root.resolve("small.bin"), content);
            TransferBed.Collecting sink = new TransferBed.Collecting();

            DownloadResult result = testBed.transfer().download(testBed.download("/small.bin"), sink, testBed.control());

            assertThat(result).as("the 850 bytes arrived and match; only closing the stream failed: %s", result).isInstanceOf(DownloadResult.Fetched.class);
            DownloadResult.Fetched fetched = (DownloadResult.Fetched) result;
            assertThat(fetched.size()).isEqualTo(850);
            assertThat(fetched.sha256()).isEqualTo(testBed.sha256(content));
            assertThat(sink.bytes()).isEqualTo(content);
            assertThat(testBed.sessions().discards()).as("the connection is fine: the session is kept").isZero();
            assertThat(entriesInRoot()).as("a download creates nothing on the target").isEqualTo(1);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0898")
    @Test
    @DisplayName("a close failure that comes with the end of the channel after the last byte is still Failed(TRANSPORT_LOST): the session is discarded and the read is not tried again")
    void closeFailureWithAChannelThatEndedIsTransportLost() throws IOException {
        try (TransferBed testBed = startWith(client -> new SftpDoubles().channelEndingAfterTheRead(client, ".bin", true, () -> { }))) {
            Files.write(root.resolve("small.bin"), pattern(850));

            DownloadResult result = testBed.transfer().download(testBed.download("/small.bin"), new TransferBed.Collecting(), testBed.control());

            assertThat(result).isEqualTo(new DownloadResult.Failed(TransferFailureCause.TRANSPORT_LOST));
            assertThat(testBed.sessions().discards()).isEqualTo(1);
            assertThat(testBed.sessions().leases()).as("no automatic second read").isEqualTo(1);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0899")
    @Test
    @DisplayName("a stop, a file that changed and a sink that failed keep their own result when closing the read stream fails as well")
    void closeFailureDoesNotReplaceTheResultOfAnEarlyEnd() throws IOException {
        try (TransferBed testBed = startWith(client -> new SftpDoubles().failingToCloseWhenReading(client, ".bin"))) {
            Path moving = root.resolve("moving.bin");
            Files.write(moving, pattern(1024 * 1024));
            Files.write(root.resolve("a.bin"), pattern(1024 * 1024));
            Files.write(root.resolve("sunk.bin"), pattern(500_000));
            CancelSource cancel = new CancelSource();

            DownloadResult stopped = testBed.transfer().download(testBed.download("/a.bin"), new TransferBed.Collecting(cancel::cancel), testBed.control(cancel));
            DownloadResult changed = testBed.transfer().download(testBed.download("/moving.bin"), new TransferBed.Collecting(() -> appendQuietly(moving)), testBed.control());
            DownloadResult sinkFailed = testBed.transfer().download(testBed.download("/sunk.bin"),
                data -> new SinkResult.Failed(new IOException("the artifact store is full")), testBed.control());

            assertThat(stopped).as("a cancel in the middle").isEqualTo(new DownloadResult.Failed(TransferFailureCause.CANCELLED));
            assertThat(changed).as("a file that changed while it was read").isEqualTo(new DownloadResult.Refused(TransferErrorCode.FILE_CHANGED, new FileDiagnostic.None()));
            assertThat(sinkFailed).as("a sink that failed").isEqualTo(new DownloadResult.Failed(TransferFailureCause.LOCAL_IO_FAILED));
            assertThat(testBed.sessions().discards()).as("none of the three lost the connection").isZero();
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0900")
    @Test
    @DisplayName("a cancel that comes after the last byte and ends the channel before the look at the file stays Failed(CANCELLED), not TRANSPORT_LOST")
    void cancelAfterTheLastByteKeepsItsCause() throws IOException {
        CancelSource cancel = new CancelSource();
        try (TransferBed testBed = startWith(client -> new SftpDoubles().channelEndingAfterTheRead(client, ".bin", false, cancel::cancel))) {
            Files.write(root.resolve("small.bin"), pattern(850));

            DownloadResult result = testBed.transfer().download(testBed.download("/small.bin"), new TransferBed.Collecting(), testBed.control(cancel));

            assertThat(result).as("the channel ended because of the cancel: %s", result).isEqualTo(new DownloadResult.Failed(TransferFailureCause.CANCELLED));
        }
    }

    private TransferBed startWith(UnaryOperator<SftpClient> fault) throws IOException {
        return TransferBed.start(root, true, new SftpDoubles.FaultyChannels(fault), ScriptedExecutor.everythingSucceeds(), (target, path) -> new PathPolicyDecision.NotApplicable());
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0901")
    @Test
    @DisplayName("a cancel that comes while the path is first looked at and ends the channel stays Failed(CANCELLED), not TRANSPORT_LOST: the live session is kept")
    void cancelDuringTheFirstLookKeepsItsCause() throws IOException {
        CancelSource cancel = new CancelSource();
        try (TransferBed testBed = startWith(client -> new SftpDoubles().channelEndingAtTheFirstLook(client, cancel::cancel))) {
            Files.write(root.resolve("small.bin"), pattern(850));
            TransferBed.Collecting sink = new TransferBed.Collecting();

            DownloadResult result = testBed.transfer().download(testBed.download("/small.bin"), sink, testBed.control(cancel));

            assertThat(result).as("the channel ended because of the cancel: %s", result).isEqualTo(new DownloadResult.Failed(TransferFailureCause.CANCELLED));
            assertThat(testBed.sessions().discards()).as("the connection is fine; only the transfer was stopped: the session is kept").isZero();
            assertThat(sink.bytes()).as("not a byte was read").isEmpty();
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0902")
    @Test
    @DisplayName("a channel that ends at the first look with nobody having stopped the transfer is still Failed(TRANSPORT_LOST) and the session is discarded")
    void lossAtTheFirstLookWithoutACauseIsTransportLost() throws IOException {
        try (TransferBed testBed = startWith(client -> new SftpDoubles().channelEndingAtTheFirstLook(client, () -> { }))) {
            Files.write(root.resolve("small.bin"), pattern(850));

            DownloadResult result = testBed.transfer().download(testBed.download("/small.bin"), new TransferBed.Collecting(), testBed.control());

            assertThat(result).isEqualTo(new DownloadResult.Failed(TransferFailureCause.TRANSPORT_LOST));
            assertThat(testBed.sessions().discards()).isEqualTo(1);
            assertThat(testBed.sessions().leases()).as("no automatic second read").isEqualTo(1);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0903")
    @Test
    @DisplayName("a loss judged at the first look logs the cause at WARN with the throwable (no remote path in the message)")
    void lossAtTheFirstLookIsLoggedWithItsCause() throws IOException, ClassNotFoundException {
        try (TransferBed testBed = startWith(client -> new SftpDoubles().channelEndingAtTheFirstLook(client, () -> { }))) {
            Files.write(root.resolve("small.bin"), pattern(850));

            DownloadResult result = testBed.transfer().download(testBed.download("/small.bin"), new TransferBed.Collecting(), testBed.control());

            assertThat(result).isEqualTo(new DownloadResult.Failed(TransferFailureCause.TRANSPORT_LOST));
            assertThat(testBed.sessions().discards()).isEqualTo(1);
            assertTheLossIsLogged(ClosedChannelException.class);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0904")
    @Test
    @DisplayName("a connection cut while the file is read logs the cause at WARN with the throwable (no remote path in the message)")
    void lossWhileReadingIsLoggedWithItsCause() throws IOException, ClassNotFoundException {
        try (TransferBed testBed = start()) {
            Files.write(root.resolve("small.bin"), pattern(1024 * 1024));
            testBed.server().injectSftpFault(SftpFault.of(SftpFault.Operation.OPEN_FOR_READ, "small.bin", SftpFault.Failure.CONNECTION_DROPPED).afterBytes(100_000));

            DownloadResult result = testBed.transfer().download(testBed.download("/small.bin"), new TransferBed.Collecting(), testBed.control());

            assertThat(result).isEqualTo(new DownloadResult.Failed(TransferFailureCause.TRANSPORT_LOST));
            assertThat(testBed.sessions().discards()).isEqualTo(1);
            assertTheLossIsLogged(IOException.class);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0905")
    @Test
    @DisplayName("a loss judged at the look after the last byte logs the cause at WARN with the throwable (no remote path in the message)")
    void lossAfterTheLastByteIsLoggedWithItsCause() throws IOException, ClassNotFoundException {
        try (TransferBed testBed = startWith(client -> new SftpDoubles().channelEndingAfterTheRead(client, ".bin", false, () -> { }))) {
            Files.write(root.resolve("small.bin"), pattern(850));

            DownloadResult result = testBed.transfer().download(testBed.download("/small.bin"), new TransferBed.Collecting(), testBed.control());

            assertThat(result).isEqualTo(new DownloadResult.Failed(TransferFailureCause.TRANSPORT_LOST));
            assertThat(testBed.sessions().discards()).isEqualTo(1);
            assertTheLossIsLogged(ClosedChannelException.class);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0906")
    @Test
    @DisplayName("(a) a cancel that ends the channel at the first look is CANCELLED and logs no lost connection")
    void aCancelAtTheFirstLookIsNotLoggedAsALoss() throws IOException {
        CancelSource cancel = new CancelSource();
        try (TransferBed testBed = startWith(client -> new SftpDoubles().channelEndingAtTheFirstLook(client, cancel::cancel))) {
            Files.write(root.resolve("small.bin"), pattern(850));

            DownloadResult result = testBed.transfer().download(testBed.download("/small.bin"), new TransferBed.Collecting(), testBed.control(cancel));

            assertThat(result).isEqualTo(new DownloadResult.Failed(TransferFailureCause.CANCELLED));
            assertThat(testBed.sessions().discards()).isZero();
            assertThat(warnings()).as("a stop by the owner is not a lost connection").isEmpty();
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0907")
    @Test
    @DisplayName("(b) a cancel that ends the channel after the last byte is CANCELLED and logs no lost connection")
    void aCancelAfterTheLastByteIsNotLoggedAsALoss() throws IOException {
        CancelSource cancel = new CancelSource();
        try (TransferBed testBed = startWith(client -> new SftpDoubles().channelEndingAfterTheRead(client, ".bin", false, cancel::cancel))) {
            Files.write(root.resolve("small.bin"), pattern(850));

            DownloadResult result = testBed.transfer().download(testBed.download("/small.bin"), new TransferBed.Collecting(), testBed.control(cancel));

            assertThat(result).isEqualTo(new DownloadResult.Failed(TransferFailureCause.CANCELLED));
            assertThat(testBed.sessions().discards()).isZero();
            assertThat(warnings()).as("a stop by the owner is not a lost connection").isEmpty();
        }
    }

    private List<ILoggingEvent> warnings() {
        return appender.list.stream().filter(event -> event.getLevel().isGreaterOrEqual(Level.WARN)).toList();
    }

    private List<ILoggingEvent> transferWarnings() {
        return transferAppender.list.stream().filter(event -> event.getLevel().isGreaterOrEqual(Level.WARN)).toList();
    }

    /** One WARN or more severe event of the downloader, with a throwable assignable to {@code expectedType} and a message that does not repeat the remote path. */
    private void assertTheLossIsLogged(Class<? extends Throwable> expectedType) throws ClassNotFoundException {
        assertThat(warnings()).as("the cause of the TRANSPORT_LOST verdict is logged once").hasSize(1);
        ILoggingEvent event = warnings().getFirst();
        assertThat(event.getThrowableProxy()).as("with the exception that caused it").isNotNull();
        Class<?> loggedType = Class.forName(event.getThrowableProxy().getClassName());
        assertThat(expectedType).isAssignableFrom(loggedType);
        assertThat(event.getFormattedMessage()).doesNotContain("small.bin");
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0908")
    @Test
    @DisplayName("a dead session while the plain SFTP channel is opened logs the cause at WARN with the throwable, while a live-session channel refusal or a cancel logs no WARN")
    void channelOpeningLogsTransportLossOnly() throws IOException {
        try (TransferBed lostBed = TransferBed.start(root, true, new SftpChannels() {
            @Override
            public SftpClient open(ClientSession session) throws IOException {
                session.close(true).await(Duration.ofSeconds(5));
                throw new ClosedChannelException();
            }
        }, ScriptedExecutor.everythingSucceeds(), (target, path) -> new PathPolicyDecision.NotApplicable())) {
            DownloadResult lost = lostBed.transfer().download(lostBed.download("/small.bin"), new TransferBed.Collecting(), lostBed.control());

            assertThat(lost).isEqualTo(new DownloadResult.Failed(TransferFailureCause.TRANSPORT_LOST));
            assertThat(lostBed.sessions().discards()).isEqualTo(1);
            assertThat(transferWarnings()).hasSize(1);
            assertThat(transferWarnings().getFirst().getThrowableProxy()).isNotNull();
            assertThat(transferWarnings().getFirst().getThrowableProxy().getClassName()).isEqualTo(ClosedChannelException.class.getName());
            assertThat(transferWarnings().getFirst().getFormattedMessage()).doesNotContain("small.bin");
        }
        transferAppender.list.clear();

        try (TransferBed refusingBed = TransferBed.start(root, TransferBed.Sudo.NO_SERVER, new SftpChannels(), ScriptedExecutor.everythingSucceeds(),
            TransferBed.refusingSessionChannels(opening -> true))) {
            DownloadResult refusedChannel = refusingBed.transfer().download(refusingBed.download("/small.bin"), new TransferBed.Collecting(), refusingBed.control());

            assertThat(refusedChannel).isEqualTo(new DownloadResult.Failed(TransferFailureCause.CHANNEL_OPEN_FAILED));
            assertThat(refusingBed.sessions().discards()).isZero();
            assertThat(transferWarnings()).as("a channel refusal on a live session is not a lost connection").isEmpty();
        }
        transferAppender.list.clear();

        CancelSource cancel = new CancelSource();
        try (TransferBed cancelledBed = TransferBed.start(root, true, new SftpChannels() {
            @Override
            public SftpClient open(ClientSession session) throws IOException {
                cancel.cancel();
                session.close(true).await(Duration.ofSeconds(5));
                throw new ClosedChannelException();
            }
        }, ScriptedExecutor.everythingSucceeds(), (target, path) -> new PathPolicyDecision.NotApplicable())) {
            DownloadResult cancelled = cancelledBed.transfer().download(cancelledBed.download("/small.bin"), new TransferBed.Collecting(), cancelledBed.control(cancel));

            assertThat(cancelled).isEqualTo(new DownloadResult.Failed(TransferFailureCause.CANCELLED));
            assertThat(transferWarnings()).as("a stop by the owner is not logged as a lost connection").isEmpty();
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0909")
    @Test
    @DisplayName("a file that is not there is FILE_NOT_FOUND, a missing directory is PARENT_NOT_FOUND, a directory is UNSAFE_PATH")
    void missingAndWrongKinds() throws IOException {
        try (TransferBed testBed = start()) {
            Files.createDirectory(root.resolve("folder"));

            DownloadResult missing = testBed.transfer().download(testBed.download("/missing.bin"), new TransferBed.Collecting(), testBed.control());
            DownloadResult noFolder = testBed.transfer().download(testBed.download("/nowhere/x.bin"), new TransferBed.Collecting(), testBed.control());
            DownloadResult directory = testBed.transfer().download(testBed.download("/folder"), new TransferBed.Collecting(), testBed.control());

            assertThat(missing).isEqualTo(new DownloadResult.Refused(TransferErrorCode.FILE_NOT_FOUND, new FileDiagnostic.None()));
            assertThat(noFolder).isInstanceOf(DownloadResult.Refused.class);
            assertThat(((DownloadResult.Refused) noFolder).code()).isEqualTo(TransferErrorCode.PARENT_NOT_FOUND);
            assertThat(directory).isEqualTo(new DownloadResult.Refused(TransferErrorCode.UNSAFE_PATH, new FileDiagnostic.None()));
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0910")
    @Test
    @DisplayName("a file swapped between lstat and open is caught by fstat before sink.expect or any byte is read")
    void fileSwappedBetweenLstatAndOpenIsRejectedBeforeReadingAByte() throws IOException {
        Path target = root.resolve("target.bin");
        Files.write(target, pattern(512));
        try (TransferBed testBed = startWith(client -> new SftpDoubles().runningBeforeReadOpen(client, "/target.bin", () -> {
            try {
                // Simulate a TOCTOU swap right after checker.inspect() lstat and immediately before open(Read).
                Files.writeString(target, "secret-replacement-bytes-that-must-not-leak");
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
        }))) {
            TransferBed.Collecting sink = new TransferBed.Collecting();

            DownloadResult result = testBed.transfer().download(testBed.download("/target.bin"), sink, testBed.control());

            assertThat(result).isEqualTo(new DownloadResult.Refused(TransferErrorCode.FILE_CHANGED, new FileDiagnostic.None()));
            assertThat(sink.announcements()).as("sink.expect must not be called for a swapped descriptor").isZero();
            assertThat(sink.bytes()).as("not a single byte of the swapped file may be read").isEmpty();
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0911")
    @Test
    @DisplayName("S3-SF-14 a file that changes while it is read is FILE_CHANGED; what the sink took is the caller's to delete")
    void changedWhileReading() throws IOException {
        try (TransferBed testBed = start()) {
            Path file = root.resolve("moving.bin");
            Files.write(file, pattern(1024 * 1024));
            TransferBed.Collecting sink = new TransferBed.Collecting(() -> appendQuietly(file));

            DownloadResult result = testBed.transfer().download(testBed.download("/moving.bin"), sink, testBed.control());

            assertThat(result).isEqualTo(new DownloadResult.Refused(TransferErrorCode.FILE_CHANGED, new FileDiagnostic.None()));
        }
    }

    private static void appendQuietly(Path file) {
        try {
            Files.writeString(file, "more bytes", StandardOpenOption.APPEND);
        } catch (IOException e) {
            throw new IllegalStateException("the test could not change the file", e);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0912")
    @Test
    @DisplayName("S3-AG-09 a sink that fails ends the read at once: Failed(LOCAL_IO_FAILED), the server's file is untouched")
    void sinkFails() throws IOException {
        try (TransferBed testBed = start()) {
            Files.write(root.resolve("a.bin"), pattern(500_000));

            DownloadResult result = testBed.transfer().download(testBed.download("/a.bin"), data -> new SinkResult.Failed(new IOException("the artifact store is full")), testBed.control());

            assertThat(result).isEqualTo(new DownloadResult.Failed(TransferFailureCause.LOCAL_IO_FAILED));
            assertThat(Files.size(root.resolve("a.bin"))).isEqualTo(500_000);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0913")
    @Test
    @DisplayName("S3-EX-03 a cancel asked before the read starts is Failed(CANCELLED); a cancel in the middle ends the read with the same answer")
    void cancel() throws IOException {
        try (TransferBed testBed = start()) {
            Files.write(root.resolve("a.bin"), pattern(1024 * 1024));
            CancelSource before = new CancelSource();
            before.cancel();
            CancelSource during = new CancelSource();

            DownloadResult beforeStart = testBed.transfer().download(testBed.download("/a.bin"), new TransferBed.Collecting(), testBed.control(before));
            DownloadResult inTheMiddle = testBed.transfer().download(testBed.download("/a.bin"), new TransferBed.Collecting(during::cancel), testBed.control(during));

            assertThat(beforeStart).isEqualTo(new DownloadResult.Failed(TransferFailureCause.CANCELLED));
            assertThat(inTheMiddle).isEqualTo(new DownloadResult.Failed(TransferFailureCause.CANCELLED));
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0914")
    @Test
    @DisplayName("S3-SS-02 a session that cannot be had is Failed(CONNECT_FAILED), and a download over a dead server is no unknown outcome")
    void noSession() throws IOException {
        try (TransferBed testBed = start()) {
            testBed.server().close();

            DownloadResult result = testBed.transfer().download(testBed.download("/a.bin"), new TransferBed.Collecting(), testBed.control());

            assertThat(result).isEqualTo(new DownloadResult.Failed(TransferFailureCause.CONNECT_FAILED));
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0915")
    @Test
    @DisplayName("S3-SF-13 a download of a request the type rejects cannot be built: a path with a dot part is no path")
    void downloadRequestNeedsALegalPath() {
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> new DownloadRequest(TransferBed.TARGET, new io.github.jaeseongs95.opermand.domain.path.PosixRemotePath("/a/../b"),
            new io.github.jaeseongs95.opermand.app.remote.FileAccess.Direct(), new io.github.jaeseongs95.opermand.app.remote.PathPolicyBinding.NoRootPolicy(), TransferLimits.defaults()))
            .isInstanceOf(IllegalArgumentException.class);
    }
}
