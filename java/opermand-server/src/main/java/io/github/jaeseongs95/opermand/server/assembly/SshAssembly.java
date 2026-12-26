package io.github.jaeseongs95.opermand.server.assembly;

import java.security.SecureRandom;
import java.time.Clock;
import java.util.List;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.core.task.TaskExecutor;
import org.springframework.scheduling.TaskScheduler;

import io.github.jaeseongs95.opermand.app.remote.FilePathPolicy;
import io.github.jaeseongs95.opermand.app.remote.KeychainCredentialProvider;
import io.github.jaeseongs95.opermand.app.remote.ProfileMetadataSource;
import io.github.jaeseongs95.opermand.app.remote.ProfileSource;
import io.github.jaeseongs95.opermand.app.remote.RemoteExecutor;
import io.github.jaeseongs95.opermand.app.remote.SshCredentialSource;
import io.github.jaeseongs95.opermand.app.remote.SshSettings;
import io.github.jaeseongs95.opermand.app.storage.PrivateStorages;
import io.github.jaeseongs95.opermand.app.target.TargetSource;
import io.github.jaeseongs95.opermand.domain.classify.CommandClassifier;
import io.github.jaeseongs95.opermand.domain.id.Digester;
import io.github.jaeseongs95.opermand.ssh.exec.ChannelSignals;
import io.github.jaeseongs95.opermand.ssh.exec.ExecOutcomes;
import io.github.jaeseongs95.opermand.ssh.exec.MinaRemoteExecutor;
import io.github.jaeseongs95.opermand.ssh.hostkey.ServerKeyPolicy;
import io.github.jaeseongs95.opermand.ssh.platform.LinuxTargetPlatform;
import io.github.jaeseongs95.opermand.ssh.platform.PosixCommandLineGrammar;
import io.github.jaeseongs95.opermand.ssh.platform.PythonSourceReceiver;
import io.github.jaeseongs95.opermand.ssh.platform.RemoteScripts;
import io.github.jaeseongs95.opermand.ssh.platform.WindowsCommandLineGrammar;
import io.github.jaeseongs95.opermand.ssh.platform.WindowsCommandWrapper;
import io.github.jaeseongs95.opermand.ssh.platform.WindowsMetadataPreservingReplacer;
import io.github.jaeseongs95.opermand.ssh.platform.WindowsReparseProbe;
import io.github.jaeseongs95.opermand.ssh.platform.WindowsTargetPlatform;
import io.github.jaeseongs95.opermand.ssh.profile.EnvironmentCredentialSource;
import io.github.jaeseongs95.opermand.ssh.profile.PrivateFiles;
import io.github.jaeseongs95.opermand.ssh.profile.ProfileCatalog;
import io.github.jaeseongs95.opermand.ssh.profile.ProfileRegistry;
import io.github.jaeseongs95.opermand.ssh.profile.TomlProfileLoader;
import io.github.jaeseongs95.opermand.ssh.session.ChannelOpening;
import io.github.jaeseongs95.opermand.ssh.session.MinaClientFactory;
import io.github.jaeseongs95.opermand.ssh.session.MinaSshConnectionTester;
import io.github.jaeseongs95.opermand.ssh.session.PoolSessionSource;
import io.github.jaeseongs95.opermand.ssh.session.ProxyJumpResolver;
import io.github.jaeseongs95.opermand.ssh.session.SessionConnector;
import io.github.jaeseongs95.opermand.ssh.session.SessionReapSettings;
import io.github.jaeseongs95.opermand.ssh.session.SshAlgorithmPolicy;
import io.github.jaeseongs95.opermand.ssh.session.SshSessionPool;
import io.github.jaeseongs95.opermand.ssh.sftp.AtomicReplacer;
import io.github.jaeseongs95.opermand.ssh.sftp.DefaultSftpServerPaths;
import io.github.jaeseongs95.opermand.ssh.sftp.ElevationProbe;
import io.github.jaeseongs95.opermand.ssh.sftp.MinaRemoteFileTransfer;
import io.github.jaeseongs95.opermand.ssh.sftp.RemotePathChecker;
import io.github.jaeseongs95.opermand.ssh.sftp.SessionSource;
import io.github.jaeseongs95.opermand.ssh.sftp.SftpChannels;
import io.github.jaeseongs95.opermand.ssh.sftp.SftpDownloader;
import io.github.jaeseongs95.opermand.ssh.sftp.SftpFailureClassifier;
import io.github.jaeseongs95.opermand.ssh.sftp.SftpServerPaths;
import io.github.jaeseongs95.opermand.ssh.sftp.SftpUploader;
import io.github.jaeseongs95.opermand.ssh.sftp.SpaceProbe;
import io.github.jaeseongs95.opermand.ssh.sftp.SudoSftpChannels;
import jakarta.validation.Validator;
import tools.jackson.databind.json.JsonMapper;

/** Explicit bean registrations for the SSH execution, SFTP, session-pool, profile, host-key, and platform adapters. */
@Configuration(proxyBeanMethods = false)
public class SshAssembly {

    @Bean
    public PrivateFiles privateFiles(PrivateStorages storages) {
        return new PrivateFiles(storages);
    }

    @Bean
    public ServerKeyPolicy serverKeyPolicy(SshSettings settings, PrivateFiles privateFiles) {
        return new ServerKeyPolicy(settings, privateFiles);
    }

    @Bean
    public ProfileRegistry profileRegistry(ProfileCatalog catalog) {
        return new ProfileRegistry(catalog);
    }

    @Bean
    public TomlProfileLoader tomlProfileLoader(Validator validator) {
        return new TomlProfileLoader(validator);
    }

    @Bean
    public EnvironmentCredentialSource environmentCredentialSource(
        Environment environment,
        ProfileCatalog catalog,
        PrivateStorages storages,
        ObjectProvider<KeychainCredentialProvider> keychain,
        ObjectProvider<ProfileMetadataSource> metadataSource
    ) {
        return new EnvironmentCredentialSource(environment, catalog, storages, keychain, metadataSource);
    }

    @Bean
    public SshAlgorithmPolicy sshAlgorithmPolicy() {
        return new SshAlgorithmPolicy();
    }

    @Bean
    public MinaClientFactory minaClientFactory(SshSettings settings, SshAlgorithmPolicy algorithms) {
        return new MinaClientFactory(settings, algorithms);
    }

    @Bean
    public ProxyJumpResolver proxyJumpResolver(ProfileSource profiles, SshCredentialSource credentials) {
        return new ProxyJumpResolver(profiles, credentials);
    }

    @Bean
    public SessionConnector sessionConnector(
        ProxyJumpResolver resolver,
        MinaClientFactory clients,
        ServerKeyPolicy hostKeys,
        SshSettings settings
    ) {
        return new SessionConnector(resolver, clients, hostKeys, settings);
    }

    @Bean
    public MinaSshConnectionTester minaSshConnectionTester(SessionConnector connector) {
        return new MinaSshConnectionTester(connector);
    }

    @Bean
    public SshSessionPool sshSessionPool(
        SshSettings settings,
        SessionConnector connector,
        Clock clock,
        TaskExecutor executor,
        TaskScheduler scheduler,
        SessionReapSettings reap
    ) {
        return new SshSessionPool(settings, connector, clock, executor, scheduler, reap);
    }

    @Bean
    public PoolSessionSource poolSessionSource(SshSessionPool pool) {
        return new PoolSessionSource(pool);
    }

    @Bean
    public ChannelOpening channelOpening(TaskScheduler scheduler, Clock clock) {
        return new ChannelOpening(scheduler, clock);
    }

    @Bean
    public ChannelSignals channelSignals() {
        return new ChannelSignals();
    }

    @Bean
    public ExecOutcomes execOutcomes() {
        return new ExecOutcomes();
    }

    @Bean
    public MinaRemoteExecutor minaRemoteExecutor(
        SshSessionPool pool,
        TaskScheduler scheduler,
        TaskExecutor executor,
        Clock clock,
        ChannelSignals signals,
        SshSettings settings,
        ExecOutcomes outcomes
    ) {
        return new MinaRemoteExecutor(pool, scheduler, executor, clock, signals, settings, outcomes);
    }

    @Bean
    public RemoteScripts remoteScripts() {
        return new RemoteScripts();
    }

    @Bean
    public PosixCommandLineGrammar posixCommandLineGrammar() {
        return new PosixCommandLineGrammar();
    }

    @Bean
    public WindowsCommandLineGrammar windowsCommandLineGrammar() {
        return new WindowsCommandLineGrammar();
    }

    @Bean
    public WindowsCommandWrapper windowsCommandWrapper(RemoteScripts scripts) {
        return new WindowsCommandWrapper(scripts);
    }

    @Bean
    public PythonSourceReceiver pythonSourceReceiver(RemoteScripts scripts, Digester digester, JsonMapper jsonMapper) {
        return new PythonSourceReceiver(scripts, digester, jsonMapper);
    }

    @Bean
    public LinuxTargetPlatform linuxTargetPlatform(
        CommandClassifier classifier,
        PosixCommandLineGrammar grammar,
        PythonSourceReceiver receiver
    ) {
        return new LinuxTargetPlatform(classifier, grammar, receiver);
    }

    @Bean
    public WindowsTargetPlatform windowsTargetPlatform(
        WindowsCommandLineGrammar grammar,
        WindowsCommandWrapper wrapper,
        PythonSourceReceiver receiver
    ) {
        return new WindowsTargetPlatform(grammar, wrapper, receiver);
    }

    @Bean
    public WindowsMetadataPreservingReplacer windowsMetadataPreservingReplacer(
        WindowsCommandWrapper wrapper,
        RemoteExecutor executor
    ) {
        return new WindowsMetadataPreservingReplacer(wrapper, executor);
    }

    @Bean
    public WindowsReparseProbe windowsReparseProbe(WindowsCommandWrapper wrapper, RemoteExecutor executor) {
        return new WindowsReparseProbe(wrapper, executor);
    }

    @Bean
    public SftpChannels sftpChannels() {
        return new SftpChannels();
    }

    @Bean
    public DefaultSftpServerPaths defaultSftpServerPaths() {
        return new DefaultSftpServerPaths();
    }

    @Bean
    public SftpFailureClassifier sftpFailureClassifier() {
        return new SftpFailureClassifier();
    }

    @Bean
    public SudoSftpChannels sudoSftpChannels(
        SftpChannels plain,
        SftpFailureClassifier classifier,
        SftpServerPaths serverPaths
    ) {
        return new SudoSftpChannels(plain, classifier, serverPaths);
    }

    @Bean
    public RemotePathChecker remotePathChecker(FilePathPolicy policy, SftpFailureClassifier classifier) {
        return new RemotePathChecker(policy, classifier);
    }

    @Bean
    public SpaceProbe spaceProbe() {
        return new SpaceProbe();
    }

    @Bean
    public AtomicReplacer atomicReplacer(
        RemotePathChecker checker,
        SftpFailureClassifier classifier,
        SecureRandom random,
        Clock clock,
        WindowsMetadataPreservingReplacer windowsMetadataReplacer
    ) {
        return new AtomicReplacer(checker, classifier, random, clock, List.of(windowsMetadataReplacer));
    }

    @Bean
    public SftpUploader sftpUploader(
        RemotePathChecker checker,
        AtomicReplacer replacer,
        SftpFailureClassifier classifier,
        SftpChannels channels,
        SpaceProbe spaceProbe,
        SudoSftpChannels sudoChannels
    ) {
        return new SftpUploader(checker, replacer, classifier, channels, spaceProbe, sudoChannels);
    }

    @Bean
    public SftpDownloader sftpDownloader(
        RemotePathChecker checker,
        SftpFailureClassifier classifier,
        SftpChannels channels
    ) {
        return new SftpDownloader(checker, classifier, channels);
    }

    @Bean
    public ElevationProbe elevationProbe(RemoteExecutor executor, TargetSource targets) {
        return new ElevationProbe(executor, targets);
    }

    @Bean
    public MinaRemoteFileTransfer minaRemoteFileTransfer(
        SessionSource sessions,
        SftpChannels channels,
        RemotePathChecker checker,
        SftpUploader uploader,
        SftpDownloader downloader,
        SftpFailureClassifier classifier,
        SudoSftpChannels sudoChannels,
        ElevationProbe elevationProbe,
        TaskScheduler scheduler,
        Clock clock,
        WindowsReparseProbe windowsReparseProbe
    ) {
        return new MinaRemoteFileTransfer(
            sessions, channels, checker, uploader, downloader, classifier,
            sudoChannels, elevationProbe, scheduler, clock, List.of(windowsReparseProbe)
        );
    }
}
