package cn.ripplecraft.netherway.core;

import java.util.concurrent.TimeUnit;

/** 每个会合点独立计数，跨 Netty 事件循环合并并发拨号失败。 */
public final class RelayWarnings {
    private long lastWarning;
    private int failures;

    public synchronized String failed(int port, Throwable cause, long now) {
        if (failures++ == 0) {
            lastWarning = now;
            return L10n.tr("sniffer.rendezvousDialFailed", port, cause);
        }
        if (now - lastWarning < TimeUnit.MINUTES.toNanos(1)) {
            return null;
        }
        String summary = L10n.tr("sniffer.relayFailures", port, failures - 1);
        failures = 1;
        lastWarning = now;
        return summary;
    }

    public synchronized boolean recovered() {
        boolean report = failures != 0;
        failures = 0;
        return report;
    }
}
