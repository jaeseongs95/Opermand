package io.github.jaeseongs95.opermand.ssh.platform;

import io.github.jaeseongs95.opermand.domain.id.TargetId;
import io.github.jaeseongs95.opermand.domain.target.CapacityOverride;
import io.github.jaeseongs95.opermand.domain.target.DesktopSettings;
import io.github.jaeseongs95.opermand.domain.target.ProfileAlias;
import io.github.jaeseongs95.opermand.domain.target.Setting;
import io.github.jaeseongs95.opermand.domain.target.Target;
import io.github.jaeseongs95.opermand.domain.target.TargetDisplayName;
import io.github.jaeseongs95.opermand.domain.target.TargetOs;
import io.github.jaeseongs95.opermand.domain.target.Toggle;
import io.github.jaeseongs95.opermand.domain.target.WindowsPythonExecutable;
import io.github.jaeseongs95.opermand.domain.target.WindowsRuntime;

/** Plain builders of the domain values the platform tests need: a target of either system. */
public final class PlatformFixtures {

    /** An enabled target of the system; a Windows target has a Python configured when {@code python} is true. */
    public Target target(TargetOs os, boolean python) {
        WindowsRuntime runtime = python
            ? new WindowsRuntime(Setting.unset(), Setting.given(new WindowsPythonExecutable("C:\\Python313\\python.exe")))
            : WindowsRuntime.none();
        return new Target(new TargetId("files"), TargetDisplayName.of("Files"), new ProfileAlias("reader"), new ProfileAlias("writer"), new ProfileAlias("rev1"), Toggle.ON, os,
            os == TargetOs.WINDOWS ? runtime : WindowsRuntime.none(), new CapacityOverride.Inherited(), new CapacityOverride.Inherited(), new DesktopSettings.NoDesktop());
    }
}
