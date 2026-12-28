package io.github.x03b5.agent.acp;

import java.io.PrintStream;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Objects;

/**
 * {@link AcpServer} 的运行参数配置。
 */
public record AcpServerConfig(
        Path defaultWorkspace,
        Path sessionDir,
        boolean autoApprove,
        Duration permissionTimeout,
        PrintStream logErr) {

    public static final Duration DEFAULT_PERMISSION_TIMEOUT = Duration.ofMinutes(5);

    public AcpServerConfig {
        Objects.requireNonNull(defaultWorkspace, "defaultWorkspace 不能为空");
        defaultWorkspace = defaultWorkspace.toAbsolutePath().normalize();
        sessionDir = sessionDir == null ? null : sessionDir.toAbsolutePath().normalize();
        if (permissionTimeout == null || permissionTimeout.isNegative() || permissionTimeout.isZero()) {
            permissionTimeout = DEFAULT_PERMISSION_TIMEOUT;
        }
        logErr = logErr == null ? System.err : logErr;
    }

    public AcpServerConfig(Path defaultWorkspace, Path sessionDir, boolean autoApprove) {
        this(defaultWorkspace, sessionDir, autoApprove, DEFAULT_PERMISSION_TIMEOUT, System.err);
    }
}
