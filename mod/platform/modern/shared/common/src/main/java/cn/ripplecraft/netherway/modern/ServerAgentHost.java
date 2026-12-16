package cn.ripplecraft.netherway.modern;

import cn.ripplecraft.netherway.core.ServeRunner;
import cn.ripplecraft.netherway.core.ShortCode;
import cn.ripplecraft.netherway.core.telemetry.QualityObserver;
import java.nio.file.Path;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/** 适配本平台配置和日志；主服务和短码各有独立的进程与退避状态。 */
public final class ServerAgentHost {
    private static final Logger LOG = LogManager.getLogger(NetherwayModern.MODID);
    private static final ServeRunner.Log OUTPUT = new ServeRunner.Log() {
        @Override
        public void info(String message) {
            LOG.info(message);
        }

        @Override
        public void warn(String message, Throwable error) {
            LOG.warn(message, error);
        }
    };
    private final ServeRunner runner;

    public ServerAgentHost(ModConfig config, QualityObserver quality) {
        this(config, quality, null);
    }

    public static ServerAgentHost forShortCode(ModConfig config, String shortCode) {
        return new ServerAgentHost(config, null, shortCode);
    }

    private ServerAgentHost(ModConfig config, QualityObserver quality, String shortCode) {
        runner = new ServeRunner(config.serverBackendId(),
                shortCode == null ? config.serverParams() : ShortCode.params(shortCode),
                config.serveProxyProtocol(), quality, shortCode != null, OUTPUT);
    }

    public boolean canRelay() {
        return runner.canRelay();
    }

    public void start(Path cacheDir, int localPort, int rendezvousPort) {
        runner.start(cacheDir, localPort, rendezvousPort);
    }

    public void stop() {
        runner.stop();
    }
}
