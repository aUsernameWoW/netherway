package cn.ripplecraft.netherway.core;

import cn.ripplecraft.netherway.core.telemetry.QualityObserver;
import cn.ripplecraft.netherway.core.telemetry.QualitySummary;
import cn.ripplecraft.netherway.core.telemetry.ServeTelemetry;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** 每个 serve 独立监督；启动前的配置错误不循环重试，已就绪的进程退出后退避重建。 */
public final class ServeRunner {
    public interface Log {
        void info(String message);
        void warn(String message, Throwable error);
    }

    private static final int[] DELAYS = {2, 5, 15, 30, 60};
    private final String backend;
    private final Map<String, String> params;
    private final String proxyProtocol;
    private final QualityObserver quality;
    private final Log log;
    private final boolean shortCode;
    private final String tag;
    private final Thread hook = new Thread(this::stop, "netherway-serve-shutdown");
    private volatile boolean stopping;
    private volatile boolean ready;
    private Process process;
    // 仅监督线程访问；跨重启复用已验证的私有副本。
    private BinaryStore binaries;
    private Thread worker;

    public ServeRunner(String backend, Map<String, String> params, String proxyProtocol,
                       QualityObserver quality, boolean shortCode, Log log) {
        this.backend = backend;
        this.params = params;
        this.proxyProtocol = proxyProtocol;
        this.quality = quality;
        this.shortCode = shortCode;
        this.log = log;
        this.tag = shortCode ? "[serve:shortcode] " : "[serve] ";
    }

    /** 与 Go embeddedBrokerWanted 一致。外部 broker 的 ready 不代表本机有监听。 */
    public boolean canRelay() {
        String brokers = params.get(Credentials.PARAM_BROKERS);
        return ready && !stopping && !shortCode && (brokers == null || brokers.trim().isEmpty()
                || Credentials.containsOriginBroker(brokers));
    }

    public synchronized void start(Path dir, int port, int rendezvousPort) {
        if (worker != null || stopping) {
            return;
        }
        try {
            Runtime.getRuntime().addShutdownHook(hook);
        } catch (IllegalStateException shuttingDown) {
            return;
        }
        worker = new Thread(() -> supervise(dir, port, rendezvousPort), "netherway-serve-log");
        worker.setDaemon(true);
        worker.start();
    }

    private void supervise(Path dir, int port, int rendezvousPort) {
        int attempt = 0;
        while (!stopping) {
            ServeTelemetry telemetry = new ServeTelemetry(quality, QualitySummary.Backend.fromBackendId(backend));
            telemetry.onStartAttempt();
            Process child = launch(dir, port, rendezvousPort, telemetry);
            if (child == null) {
                return;
            }
            long started = System.nanoTime();
            pump(child, telemetry);
            boolean wasReady = ready;
            ready = false;
            int code;
            try {
                code = child.waitFor();
            } catch (InterruptedException interrupted) {
                child.destroyForcibly();
                Thread.currentThread().interrupt();
                return;
            }
            telemetry.onExit(stopping);
            synchronized (this) {
                process = null;
                if (stopping) {
                    return;
                }
                if (!wasReady && attempt == 0) {
                    log.warn(tag + L10n.tr("serve.exited", code), null);
                    return;
                }
                if (wasReady && System.nanoTime() - started >= TimeUnit.MINUTES.toNanos(1)) {
                    attempt = 0;
                }
                int delay = DELAYS[attempt];
                attempt = Math.min(attempt + 1, DELAYS.length - 1);
                log.warn(tag + L10n.tr("serve.restarting", code, delay), null);
                try {
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(delay);
                    long left;
                    while (!stopping && (left = deadline - System.nanoTime()) > 0) {
                        TimeUnit.NANOSECONDS.timedWait(this, left);
                    }
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    private Process launch(Path dir, int port, int rendezvousPort, ServeTelemetry telemetry) {
        if (!ServeCommand.supportsBackend(backend)) {
            log.warn(tag + L10n.tr("serve.backendUnsupported", backend), null);
            telemetry.onStartFailure(QualitySummary.FailureStage.START, QualitySummary.FailureCode.BACKEND_UNKNOWN);
            return null;
        }
        Platform platform;
        try {
            platform = Platform.detect();
        } catch (Platform.UnsupportedPlatformException e) {
            log.warn(tag + L10n.tr("serve.noBinary", e.getMessage()), null);
            telemetry.onStartFailure(QualitySummary.FailureStage.PLATFORM, QualitySummary.FailureCode.PLATFORM_UNSUPPORTED);
            return null;
        }
        Path exe;
        try {
            if (binaries == null) {
                binaries = new BinaryStore(dir, platform);
            }
            exe = binaries.ensureExtracted();
        } catch (IOException e) {
            log.warn(tag + L10n.tr("serve.extractFailed"), e);
            telemetry.onStartFailure(QualitySummary.FailureStage.EXTRACT, QualitySummary.FailureCode.BINARY_EXTRACT_FAILED);
            return null;
        }
        List<String> cmd = ServeCommand.build(exe, backend, params, port, new ServeCommand.Options()
                .proxyProtocol(proxyProtocol).rendezvousPort(rendezvousPort));
        log.info(tag + L10n.tr("serve.starting", platform, ServeCommand.describe(cmd)));
        ProcessBuilder pb = new ProcessBuilder(cmd).directory(dir.toFile()).redirectErrorStream(true);
        AgentProcess.applyLanguage(pb);
        synchronized (this) {
            if (stopping) {
                return null;
            }
            try {
                process = pb.start();
                return process;
            } catch (IOException e) {
                log.warn(tag + L10n.tr("serve.startFailed"), e);
                telemetry.onStartFailure(QualitySummary.FailureStage.START, QualitySummary.FailureCode.AGENT_START_FAILED);
                return null;
            }
        }
    }

    private void pump(Process child, ServeTelemetry telemetry) {
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                child.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                String text = line.trim();
                if (text.isEmpty()) {
                    continue;
                }
                telemetry.onLogLine(text);
                if (text.startsWith(ServeTelemetry.GONC_READY_MARKER) && !ready && !stopping) {
                    ready = true;
                    if (shortCode) {
                        log.info(L10n.tr("shortcode.enabled", ShortCode.PREFIX));
                    }
                }
                if (text.startsWith(ServeTelemetry.GONC_WARN_MARKER)) {
                    log.warn(tag + text, null);
                } else {
                    log.info(tag + text);
                }
            }
        } catch (IOException closed) {
            child.destroyForcibly();
        }
    }

    public void stop() {
        Process child;
        synchronized (this) {
            if (stopping) {
                return;
            }
            stopping = true;
            notifyAll();
            child = process;
        }
        try {
            Runtime.getRuntime().removeShutdownHook(hook);
        } catch (IllegalStateException ignored) {
            // JVM 已在退出。
        }
        if (child != null) {
            child.destroy();
            try {
                if (!child.waitFor(3, TimeUnit.SECONDS)) {
                    child.destroyForcibly();
                }
            } catch (InterruptedException e) {
                child.destroyForcibly();
                Thread.currentThread().interrupt();
            }
            log.info(tag + L10n.tr("serve.stopped"));
        }
    }
}
