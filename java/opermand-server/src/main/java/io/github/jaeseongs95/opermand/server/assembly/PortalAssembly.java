package io.github.jaeseongs95.opermand.server.assembly;

import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

import io.github.jaeseongs95.opermand.app.file.DirectTransferService;
import io.github.jaeseongs95.opermand.app.file.OperationUploadAdmission;

/**
 * Complete product assembly combining {@link CoreAssembly}, execution services, and the SSH adapter.
 * Settings ({@link StorageSettings}, SSH settings, profiles, limits, targets, pools) are provided by
 * {@link SettingsAssembly} in production or by test configurations.
 */
@Configuration(proxyBeanMethods = false)
@Import({CoreAssembly.class, OperationUploadAdmission.class, DirectTransferService.class})
@ComponentScan(basePackages = {
    "io.github.jaeseongs95.opermand.app.event",
    "io.github.jaeseongs95.opermand.app.admission",
    "io.github.jaeseongs95.opermand.app.operation",
    "io.github.jaeseongs95.opermand.app.execution",
    "io.github.jaeseongs95.opermand.app.recovery",
    "io.github.jaeseongs95.opermand.app.target",
    "io.github.jaeseongs95.opermand.ssh.session",
    "io.github.jaeseongs95.opermand.ssh.exec",
    "io.github.jaeseongs95.opermand.ssh.sftp",
    "io.github.jaeseongs95.opermand.ssh.platform",
    "io.github.jaeseongs95.opermand.ssh.cli",
    "io.github.jaeseongs95.opermand.ssh.profile",
    "io.github.jaeseongs95.opermand.ssh.hostkey"
})
public class PortalAssembly {
}
