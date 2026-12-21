package cn.ripplecraft.netherway.core;

import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import cn.ripplecraft.netherway.core.telemetry.QualityObserver;
import cn.ripplecraft.netherway.core.telemetry.QualitySummary;
import cn.ripplecraft.netherway.core.telemetry.QualityWindow;

/**
 * 启动期多服务预热：每份缓存/预取凭证对应一条独立的本地隧道，
 * 平台层再为它维护一个直连条目。一个客户端因此可以同时保持多个
 * 已建立的 P2P 通路，玩家选哪个条目就走哪条。
 *
 * <p><b>只串行打洞，不串行已建立的隧道。</b>同一 NAT 上同时打多个洞会
 * 互相干扰，所以管理线程逐个建联；某条一旦 READY，其 agent 就独立
 * 守望，管理线程继续去建下一条。进服后的升级打洞也经同一把门闩
 * 与预热互斥，且优先于下一条后台预热。
 *
 * <p>这个类只管“凭证 → 本地 TCP 端口”。它不选服务器、不排名、
 * 不判断玩家应该去哪；多服务器只是多份建联状态并存。
 */
public final class WarmupController {

    /** 升级侧的观察口，用来让后台预热给玩家当前连接让路。 */
    public interface UpgradeGate {
        boolean punching();

        long punchWaitBoundMs();

        /**
         * 该房间的隧道是否正承载玩家当前连接（复用/采认/救援之后）。
         * agent 上报 degraded 时据此决定能不能拆掉重建——玩家脚下的
         * 隧道绝不主动拆：真断了会表现为掉线并复位状态机，误报则
         * 什么都不该动。默认 false 保持旧行为。
         */
        default boolean roomInUse(String dedupKey) {
            return false;
        }
    }

    /**
     * 升级侧的救援口：预热隧道 READY 时回调，供「玩家正经中转游玩、
     * 本会话升级已放弃」的连接就地切换。回调在预热管理线程触发。
     */
    public interface ReadyObserver {
        void onWarmTunnelReady(Credentials cred, AgentEvent event);
    }

    /**
     * Credentials that exist outside the cache and outlive nothing: today the
     * invite codes sitting in the player's server list ({@link InviteCode}).
     * Polled every manager round on the warm-up thread; the result is merged
     * after the cached credentials, so on a key clash the source wins. An
     * entry that disappears from the source has its tunnel torn down on the
     * next round, exactly like a cache file that went away. Implementations
     * must be cheap and never throw.
     */
    public interface CredentialSource {
        List<Credentials> current();
    }

    /** 平台层关心的时刻。回调在后台线程触发，实现自行转到游戏主线程。 */
    public interface Listener {
        void onTunnelStarting(Credentials cred, int port);

        /** 隧道已经通过探测，可以承载 Minecraft 连接。 */
        default void onTunnelReady(Credentials cred, AgentEvent event) {
        }

        /** 曾经 READY 的隧道不再可用；旧通知可能晚于同入口的新隧道。 */
        default void onTunnelClosed(Credentials cred, int port) {
        }
    }

    /** 就绪隧道的完整快照。 */
    private static final class Ready {
        final Credentials cred;
        final AgentEvent event;
        final AgentProcess proc; // 测试注入时为 null

        Ready(Credentials cred, AgentEvent event, AgentProcess proc) {
            this.cred = cred;
            this.event = event;
            this.proc = proc;
        }
    }

    /** 一个服务入口的预热状态；字段由 roomsLock 保护。 */
    private static final class RoomState {
        Credentials cred;
        Ready ready;
        AgentProcess agent;
        int backoffAttempt;
        long nextAttemptAt;
        boolean addressWarningLogged;
        /** agent 上报隧道持续自检失败；下一环由 {@link #teardownDegraded} 处理。 */
        boolean degraded;
        final QualityWindow qualityWindow = new QualityWindow(QualitySummary.Path.WARMUP,
                QualitySummary.Source.COLD_AGENT);

        RoomState(Credentials cred) {
            this.cred = cred;
        }
    }

    private final ClientBridge bridge;
    private final CredentialCache cache;
    private final Timings timings;
    private final Listener listener;
    /** 首条隧道期望的本地端口；后续隧道撞端口时 agent 自动改用空闲端口。 */
    private final int bindPort;
    private final Prefetcher prefetcher;
    private final QualityObserver quality;

    private final AtomicBoolean started = new AtomicBoolean(false);
    private final Object roomsLock = new Object();
    private final Map<String, RoomState> rooms = new LinkedHashMap<String, RoomState>();
    /** 置位后管理循环把下一次预取提前到现在（degraded 触发的立即对账）。 */
    private final AtomicBoolean prefetchAsap = new AtomicBoolean(false);

    /** 预热/升级打洞共用的互斥门闩。 */
    private final Object punchLock = new Object();
    private boolean warmPunching;
    private boolean upgradeWaiting;
    private boolean upgradeReserved;
    private long punchWaitMs;

    private volatile boolean stopped;
    private volatile Thread worker;
    private volatile UpgradeGate upgradeGate;
    private volatile ReadyObserver readyObserver;
    private volatile CredentialSource credentialSource;
    /** agent 最近探测出的 NAT 形态；宿主网络属性，各房间共享。 */
    private volatile QualitySummary.Nat lastNat = QualitySummary.Nat.UNKNOWN;

    public WarmupController(ClientBridge bridge, CredentialCache cache, Timings timings,
                            Listener listener, int bindPort, Prefetcher prefetcher) {
        this(bridge, cache, timings, listener, bindPort, prefetcher, QualityObserver.NOOP);
    }

    public WarmupController(ClientBridge bridge, CredentialCache cache, Timings timings,
                            Listener listener, int bindPort, Prefetcher prefetcher,
                            QualityObserver quality) {
        this.bridge = bridge;
        this.cache = cache;
        this.timings = timings == null ? Timings.defaults() : timings.normalized();
        this.listener = listener;
        this.bindPort = bindPort;
        this.prefetcher = prefetcher;
        this.quality = quality == null ? QualityObserver.NOOP : quality;
    }

    /** 在后台启动多服务预热管理器。重复调用只生效一次。 */
    public void start() {
        if (!started.compareAndSet(false, true)) {
            return;
        }
        Thread w = new Thread(new Runnable() {
            @Override
            public void run() {
                runWarmupLoop();
            }
        }, "netherway-warmup");
        w.setDaemon(true);
        worker = w;
        w.start();
    }

    private void runWarmupLoop() {
        if (bridge == null || cache == null) {
            return;
        }
        Platform platform;
        try {
            platform = Platform.detect();
        } catch (Platform.UnsupportedPlatformException e) {
            bridge.debug(L10n.tr("warmup.platformUnsupported", e.getMessage()));
            observe(QualitySummary.of(QualitySummary.Path.WARMUP,
                    QualitySummary.Stage.ROUND_FINISHED, QualitySummary.Outcome.FAILED)
                    .withFailure(QualitySummary.FailureStage.PLATFORM,
                            QualitySummary.FailureCode.PLATFORM_UNSUPPORTED));
            return;
        }
        Path cacheDir = bridge.cacheDirectory();
        Path exe;
        try {
            exe = new BinaryStore(cacheDir, platform).ensureExtracted();
        } catch (Exception e) {
            bridge.warn(L10n.tr("warmup.extractFailed"), e);
            observe(QualitySummary.of(QualitySummary.Path.WARMUP,
                    QualitySummary.Stage.ROUND_FINISHED, QualitySummary.Outcome.FAILED)
                    .withFailure(QualitySummary.FailureStage.EXTRACT,
                            QualitySummary.FailureCode.BINARY_EXTRACT_FAILED));
            return;
        }

        long nextPrefetchAt = 0L;
        boolean loggedIdle = false;
        while (!stopped) {
            try {
                teardownDegraded();
                if (prefetchAsap.getAndSet(false)) {
                    nextPrefetchAt = 0L;
                }
                long now = System.currentTimeMillis();
                if (prefetcher != null && now >= nextPrefetchAt) {
                    prefetcher.refresh(cache);
                }

                reconcile(desiredCredentials());
                boolean empty;
                synchronized (roomsLock) {
                    empty = rooms.isEmpty();
                }
                if (prefetcher != null && now >= nextPrefetchAt) {
                    // 无凭证时快些重试；已有服务时只慢速对账。轮换发现的
                    // 主路径是隧道进程退出（会话死亡即 agent 退出，下一环
                    // 重建）或保留的 degraded 事件（经 teardownDegraded 立即
                    // 触发对账），这里只兜「隧道还活着但密钥换了」的底。
                    nextPrefetchAt = System.currentTimeMillis()
                            + (empty ? timings.warmupRetryDelayMs(0)
                                     : timings.prefetchRefreshMs());
                }

                if (empty) {
                    // Nothing to do and no way for anything to appear later:
                    // neither a prefetcher nor a credential source (a source
                    // can start empty and grow when the player adds an invite).
                    if (prefetcher == null && credentialSource == null) {
                        bridge.debug(L10n.tr("warmup.noCredentials"));
                        return;
                    }
                    if (!loggedIdle) {
                        bridge.info(L10n.tr("warmup.idle"));
                        loggedIdle = true;
                    }
                } else {
                    loggedIdle = false;
                    runDueAttempts(exe, cacheDir);
                }

                Thread.sleep(managerPollMs());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (Exception e) {
                bridge.warn(L10n.tr("warmup.loopError"), e);
                try {
                    Thread.sleep(timings.warmupRetryDelayMs(0));
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    /**
     * The desired set for this round: everything in the cache, then whatever
     * the {@link CredentialSource} currently holds. Later entries win in
     * {@link #reconcile}'s keyed map, so a source credential overrides a
     * cached one for the same target. Package-private for the self-test.
     */
    List<Credentials> desiredCredentials() throws IOException {
        List<Credentials> out = new ArrayList<Credentials>(cache.loadAll());
        CredentialSource source = credentialSource;
        if (source != null) {
            List<Credentials> extra = source.current();
            if (extra != null) {
                out.addAll(extra);
            }
        }
        return out;
    }

    /** 把缓存当作希望集合：新增目标建状态，参数轮换时重建对应隧道。包内可见供自检直接驱动。 */
    void reconcile(List<Credentials> cached) {
        Map<String, Credentials> desired = new LinkedHashMap<String, Credentials>();
        for (Credentials cred : cached) {
            desired.put(cred.dedupKey(), cred);
        }
        List<AgentProcess> close = new ArrayList<AgentProcess>();
        List<Ready> closedReady = new ArrayList<Ready>();
        synchronized (roomsLock) {
            java.util.Iterator<Map.Entry<String, RoomState>> it = rooms.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<String, RoomState> entry = it.next();
                if (!desired.containsKey(entry.getKey())) {
                    if (entry.getValue().agent != null) {
                        close.add(entry.getValue().agent);
                    }
                    if (entry.getValue().ready != null) {
                        closedReady.add(entry.getValue().ready);
                    }
                    it.remove();
                }
            }
            for (Map.Entry<String, Credentials> entry : desired.entrySet()) {
                RoomState room = rooms.get(entry.getKey());
                if (room == null) {
                    rooms.put(entry.getKey(), new RoomState(entry.getValue()));
                    continue;
                }
                Credentials previous = room.cred;
                room.cred = entry.getValue();
                if (!previous.sameConnectionAs(room.cred)) {
                    if (room.agent != null) {
                        close.add(room.agent);
                    }
                    if (room.ready != null) {
                        closedReady.add(room.ready);
                    }
                    room.agent = null;
                    room.ready = null;
                    room.backoffAttempt = 0;
                    room.nextAttemptAt = 0L;
                    room.addressWarningLogged = false;
                    room.degraded = false;
                    bridge.info(L10n.tr("warmup.paramsUpdated", room.cred.room()));
                }
            }
        }
        notifyClosed(closedReady);
        closeAll(close);
    }

    /**
     * agent 上报就绪后的隧道持续自检失败；回调在 agent 的读线程触发，
     * 这里只做标记，拆除与重建都留给管理线程（{@link #teardownDegraded}）。
     * proc 校验挡掉迟到的旧事件：房间被参数轮换重建后，旧 agent 的
     * 上报不能拆掉新隧道。
     */
    void onTunnelDegraded(String dedupKey, AgentProcess proc) {
        String roomName;
        synchronized (roomsLock) {
            RoomState room = rooms.get(dedupKey);
            if (room == null || room.ready == null || room.ready.proc != proc) {
                return;
            }
            room.degraded = true;
            roomName = room.cred.room();
        }
        bridge.debug(L10n.tr("warmup.degradedReported", roomName));
    }

    /**
     * 把 agent 报告失效的隧道摘下来立即重建，并提前一次凭证对账
     * （失效的典型原因是服务端重启换钥，旧密钥重打也打不通）。
     * 正承载玩家连接的房间除外——那条隧道真断了会表现为掉线并复位
     * 状态机，之后的再次上报会命中重建；误报则不该动玩家脚下的隧道。
     * 包内可见以便自检直接驱动（管理线程每环调用它）。
     */
    void teardownDegraded() {
        List<AgentProcess> close = new ArrayList<AgentProcess>();
        List<Ready> closedReady = new ArrayList<Ready>();
        List<String> rebuilding = new ArrayList<String>();
        UpgradeGate gate = upgradeGate;
        synchronized (roomsLock) {
            for (RoomState room : rooms.values()) {
                if (!room.degraded) {
                    continue;
                }
                room.degraded = false;
                if (room.ready == null) {
                    continue; // 参数轮换等路径已经处理过这条隧道
                }
                if (gate != null && gate.roomInUse(room.cred.dedupKey())) {
                    bridge.debug(L10n.tr("warmup.degradedInUse", room.cred.room()));
                    continue;
                }
                if (room.agent != null) {
                    close.add(room.agent);
                }
                closedReady.add(room.ready);
                room.agent = null;
                room.ready = null;
                room.backoffAttempt = 0;
                room.nextAttemptAt = 0L;
                rebuilding.add(room.cred.room());
            }
        }
        for (String roomName : rebuilding) {
            bridge.info(L10n.tr("warmup.tunnelDegraded", roomName));
        }
        if (!rebuilding.isEmpty()) {
            prefetchAsap.set(true);
        }
        notifyClosed(closedReady);
        closeAll(close);
        // 刻意不发遥测：随后的重建轮会产生自己的成败摘要，这里再报
        // 一次 TUNNEL_LOST 只会把一次失效算成两条。
    }

    /** 每环只串行执行到期尝试；READY 的 agent 不阻塞后续服务。 */
    private void runDueAttempts(Path exe, Path cacheDir) throws InterruptedException {
        List<RoomState> snapshot;
        synchronized (roomsLock) {
            snapshot = new ArrayList<RoomState>(rooms.values());
        }
        for (RoomState room : snapshot) {
            if (stopped) {
                return;
            }
            long now = System.currentTimeMillis();
            Ready ready;
            synchronized (roomsLock) {
                ready = room.ready;
            }
            if (ready != null) {
                if (alive(ready)) {
                    continue;
                }
                synchronized (roomsLock) {
                    if (room.ready == ready) {
                        room.ready = null;
                        room.agent = null;
                        room.backoffAttempt = 0;
                        room.nextAttemptAt = 0L;
                    }
                }
                if (ready.proc != null) {
                    ready.proc.close();
                }
                notifyClosed(ready);
                observe(room.cred, room.qualityWindow.failed(QualitySummary.Stage.TUNNEL_LOST,
                        QualitySummary.FailureStage.BACKEND,
                        QualitySummary.FailureCode.BACKEND_EXITED));
                bridge.info(L10n.tr("warmup.tunnelExited", room.cred.room()));
            }

            Credentials cred;
            synchronized (roomsLock) {
                cred = room.cred;
                if (room.ready != null || now < room.nextAttemptAt) {
                    continue;
                }
                if (cred.needsRendezvousAddress()) {
                    if (!room.addressWarningLogged) {
                        bridge.info(L10n.tr("warmup.staleCacheNoAddress", cred.room()));
                        room.addressWarningLogged = true;
                    }
                    scheduleRetry(room);
                    continue;
                }
            }

            if (!acquireWarmPunch(cred)) {
                return;
            }
            boolean becameReady = false;
            try {
                becameReady = runAttempt(room, cred, exe, cacheDir);
            } catch (Exception e) {
                bridge.warn(L10n.tr("warmup.attemptError", cred.room()), e);
            } finally {
                releaseWarmPunch();
            }
            synchronized (roomsLock) {
                if (becameReady) {
                    room.backoffAttempt = 0;
                    room.nextAttemptAt = Long.MAX_VALUE;
                } else if (room.ready == null) {
                    scheduleRetry(room);
                }
            }
            // 玩家进服的升级请求优先于下一个后台目标。
            if (upgradeBusy()) {
                return;
            }
        }
    }

    private boolean runAttempt(final RoomState room, final Credentials cred,
                               Path exe, Path cacheDir) throws Exception {
        final Path agentLog = cacheDir.resolve("tunnel-warmup-" + shortId(cred.dedupKey()) + ".log");
        bridge.info(L10n.tr("warmup.attempt", cred.room(), cred.backendId()));
        bridge.debug(L10n.tr("warmup.agentCommand", AgentProcess.describeCommand(
                AgentProcess.buildCommand(exe, cred, timings, agentLog, bindPort))));

        long waitMs = timings.outcomeWaitMs(cred.punchTimeoutMs());
        final java.util.concurrent.atomic.AtomicReference<AgentProcess> procRef =
                new java.util.concurrent.atomic.AtomicReference<AgentProcess>();
        AgentProcess proc = null;
        boolean retained = false;
        try {
            try {
                proc = AgentProcess.start(exe, cred, timings, cacheDir, agentLog, bindPort,
                        new AgentProcess.Listener() {
                            @Override
                            public void onEvent(AgentEvent event) {
                                bridge.debug(L10n.tr("warmup.agentEvent", cred.room(), event));
                                if (event.type() == AgentEvent.Type.STARTING) {
                                    room.qualityWindow.markAttempts(1);
                                    if (event.port() > 0 && listener != null) {
                                        listener.onTunnelStarting(cred, event.port());
                                    }
                                }
                                // degraded 只在 READY 之后出现；procRef 此时必已就位
                                if (event.type() == AgentEvent.Type.DEGRADED) {
                                    onTunnelDegraded(cred.dedupKey(), procRef.get());
                                }
                            }

                            @Override
                            public void onStderrLine(String line) {
                                bridge.debug(L10n.tr("warmup.agentStderr", cred.room(), line));
                            }
                        });
                procRef.set(proc);
            } catch (java.io.IOException e) {
                observe(cred, room.qualityWindow.failed(QualitySummary.Stage.ROUND_FINISHED,
                        QualitySummary.FailureStage.START,
                        QualitySummary.FailureCode.AGENT_START_FAILED));
                throw e;
            } catch (RuntimeException e) {
                observe(cred, room.qualityWindow.failed(QualitySummary.Stage.ROUND_FINISHED,
                        QualitySummary.FailureStage.START,
                        QualitySummary.FailureCode.AGENT_START_FAILED));
                throw e;
            }

            AgentEvent outcome = proc.awaitOutcome(waitMs);
            if (outcome != null) {
                rememberNat(outcome);
            }
            if (outcome != null && outcome.type() == AgentEvent.Type.READY) {
                synchronized (roomsLock) {
                    if (stopped || rooms.get(cred.dedupKey()) != room) {
                        return false;
                    }
                    room.agent = proc;
                    room.ready = new Ready(room.cred, outcome, proc);
                }
                retained = true;
                bridge.info(L10n.tr("warmup.ready",
                        cred.room(), outcome.port(), outcome.rttMs()));
                if (listener != null) {
                    outcome.route.check(room.cred, outcome, bridge.routeProbe(), bridge);
                    if (readyEvent(room.cred.dedupKey()) != outcome) return false;
                    listener.onTunnelReady(room.cred, outcome);
                }
                notifyReadyObserver(room.cred, outcome);
                observe(cred, room.qualityWindow.succeeded(QualitySummary.Stage.TUNNEL_READY,
                        outcome.elapsedMs(), outcome.rttMs()));
                return true;
            }

            String why = outcome == null ? L10n.tr("reason.warmupOutcomeTimeout")
                    : (outcome.reason() == null ? L10n.tr("reason.punchFailed") : outcome.reason());
            bridge.info(L10n.tr("warmup.notReady", cred.room(), why));
            if (outcome != null) {
                evictUnsupported(room, cred, outcome);
            }
            if (outcome == null) {
                observe(cred, room.qualityWindow.failed(QualitySummary.Stage.ROUND_FINISHED,
                        QualitySummary.FailureStage.PROBE,
                        QualitySummary.FailureCode.READY_PROBE_TIMEOUT));
            } else {
                observe(cred, room.qualityWindow.failed(QualitySummary.Stage.ROUND_FINISHED,
                        QualitySummary.FailureStage.fromWire(outcome.failureStage()),
                        QualitySummary.FailureCode.fromWire(outcome.failureCode())));
            }
            return false;
        } finally {
            if (!retained && proc != null) {
                proc.close();
            }
        }
    }

    /**
     * A credential the agent cannot serve at all ({@code backend_unknown})
     * is dropped from the cache and from the room table on the spot: it would
     * otherwise be re-read from disk every round and keep taking a punch slot
     * away from credentials that can succeed. Typical case: a cache file left
     * behind by a build that shipped a backend this one no longer has.
     * Package-private so the self-test can drive it without an agent.
     *
     * @return true if the credential was evicted
     */
    boolean evictUnsupported(RoomState room, Credentials cred, AgentEvent outcome) {
        if (outcome == null || !outcome.isUnsupportedBackend()) {
            return false;
        }
        synchronized (roomsLock) {
            if (room != null && rooms.get(cred.dedupKey()) == room) {
                rooms.remove(cred.dedupKey());
            }
        }
        if (cache != null) {
            cache.evict(cred);
        }
        bridge.info(L10n.tr("warmup.evictUnsupported", cred.room(), cred.backendId()));
        return true;
    }

    /** Test seam for {@link #evictUnsupported(RoomState, Credentials, AgentEvent)}. */
    boolean evictUnsupportedForTest(Credentials cred, AgentEvent outcome) {
        RoomState room;
        synchronized (roomsLock) {
            room = rooms.get(cred.dedupKey());
        }
        return evictUnsupported(room, cred, outcome);
    }

    /** Test seam: whether the room table currently tracks the credential. */
    boolean tracksForTest(Credentials cred) {
        synchronized (roomsLock) {
            return rooms.containsKey(cred.dedupKey());
        }
    }

    private void scheduleRetry(RoomState room) {
        long delay = timings.warmupRetryDelayMs(room.backoffAttempt++);
        room.nextAttemptAt = System.currentTimeMillis() + delay;
        bridge.debug(L10n.tr("warmup.retryIn", room.cred.room(), delay / 1000));
    }

    private long managerPollMs() {
        return Math.max(100L, Math.min(1000L, timings.probeIntervalMs()));
    }

    // ---------- 打洞互斥 ----------

    private boolean acquireWarmPunch(Credentials cred) throws InterruptedException {
        synchronized (punchLock) {
            while (!stopped) {
                if (!upgradeWaiting && !upgradeReserved && !upgradeBusy()) {
                    warmPunching = true;
                    punchWaitMs = timings.outcomeWaitMs(cred.punchTimeoutMs());
                    return true;
                }
                punchLock.wait(managerPollMs());
            }
            return false;
        }
    }

    private void releaseWarmPunch() {
        synchronized (punchLock) {
            warmPunching = false;
            punchWaitMs = 0L;
            punchLock.notifyAll();
        }
    }

    /**
     * 升级 worker 在起冷 agent 前预留打洞权。方法会等当前预热尝试结束，
     * 并阻止管理器抢先开始下一个服务。返回 false 表示预热已彻底停止，
     * 升级可照常独立进行。
     */
    boolean reserveUpgradePunch() {
        synchronized (punchLock) {
            upgradeWaiting = true;
            try {
                while (warmPunching && !stopped) {
                    try {
                        punchLock.wait(managerPollMs());
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return false;
                    }
                }
                if (stopped) {
                    return false;
                }
                upgradeReserved = true;
                return true;
            } finally {
                upgradeWaiting = false;
                punchLock.notifyAll();
            }
        }
    }

    void releaseUpgradePunch() {
        synchronized (punchLock) {
            upgradeReserved = false;
            punchLock.notifyAll();
        }
    }

    public boolean punching() {
        synchronized (punchLock) {
            return warmPunching;
        }
    }

    public long punchWaitBoundMs() {
        synchronized (punchLock) {
            return punchWaitMs > 0 ? punchWaitMs : timings.outcomeWaitMs();
        }
    }

    public void setUpgradeGate(UpgradeGate gate) {
        this.upgradeGate = gate;
        synchronized (punchLock) {
            punchLock.notifyAll();
        }
    }

    public void setReadyObserver(ReadyObserver observer) {
        this.readyObserver = observer;
    }

    /**
     * Installs the out-of-cache credential source. Set it before
     * {@link #start()}: an empty cache with no prefetcher and no source ends
     * the manager thread for good, whereas a source that is merely empty
     * right now keeps it polling.
     */
    public void setCredentialSource(CredentialSource source) {
        this.credentialSource = source;
    }

    private boolean upgradeBusy() {
        UpgradeGate gate = upgradeGate;
        return gate != null && gate.punching();
    }

    // ---------- 就绪查询 ----------

    public Integer readyPort(String dedupKey) {
        synchronized (roomsLock) {
            RoomState room = rooms.get(dedupKey);
            // degraded 的隧道从标记那一刻起就不再对外供给：路由、复用与
            // 采认都不该把玩家送上一条 agent 自己都说打不通的隧道。
            return room == null || room.ready == null || room.degraded || !alive(room.ready)
                    ? null : Integer.valueOf(room.ready.event.port());
        }
    }

    public AgentEvent readyEvent(String dedupKey) {
        synchronized (roomsLock) {
            RoomState room = rooms.get(dedupKey);
            return room == null || room.ready == null || room.degraded || !alive(room.ready)
                    ? null : room.ready.event;
        }
    }

    /** 按本地端口反查就绪隧道，用于采认玩家从某个直连条目进服。 */
    public Credentials credentialsForPort(int port) {
        synchronized (roomsLock) {
            for (RoomState room : rooms.values()) {
                if (room.ready != null && !room.degraded
                        && room.ready.event.port() == port && alive(room.ready)) {
                    return room.cred;
                }
            }
            return null;
        }
    }

    private static boolean alive(Ready ready) {
        return ready.proc == null || ready.proc.isAlive();
    }

    /** 彻底停止管理器与所有预热隧道。 */
    public void shutdown() {
        stopped = true;
        Thread w = worker;
        worker = null;
        if (w != null) {
            w.interrupt();
        }
        synchronized (punchLock) {
            punchLock.notifyAll();
        }
        List<AgentProcess> close = new ArrayList<AgentProcess>();
        List<Ready> closedReady = new ArrayList<Ready>();
        synchronized (roomsLock) {
            for (RoomState room : rooms.values()) {
                if (room.agent != null) {
                    close.add(room.agent);
                }
                if (room.ready != null) {
                    closedReady.add(room.ready);
                }
            }
            rooms.clear();
        }
        notifyClosed(closedReady);
        closeAll(close);
    }

    /** 仅测试：可重复注入多个就绪服务，免得真起进程。 */
    void injectReadyForTest(Credentials cred, AgentEvent event) {
        Ready previous;
        synchronized (roomsLock) {
            RoomState room = rooms.get(cred.dedupKey());
            if (room == null) {
                room = new RoomState(cred);
                rooms.put(cred.dedupKey(), room);
            }
            previous = room.ready;
            room.cred = cred;
            room.ready = new Ready(cred, event, null);
        }
        notifyClosed(previous);
        if (listener != null) {
            listener.onTunnelReady(cred, event);
        }
        notifyReadyObserver(cred, event);
    }

    private void notifyReadyObserver(Credentials cred, AgentEvent event) {
        ReadyObserver observer = readyObserver;
        if (observer == null) {
            return;
        }
        try {
            observer.onWarmTunnelReady(cred, event);
        } catch (RuntimeException e) {
            // 救援失败只损失一次就地切换，绝不能连累预热隧道本身
            bridge.warn(L10n.tr("warmup.readyObserverError"), e);
        }
    }

    /** agent 事件带 NAT 分类时记住它；unknown 不覆盖已知值。 */
    private void rememberNat(AgentEvent event) {
        QualitySummary.Nat nat = QualitySummary.Nat.fromWire(event.nat());
        if (nat != QualitySummary.Nat.UNKNOWN) {
            lastNat = nat;
        }
    }

    /** 有房间上下文的摘要在这里盖上 backend/nat 维度。 */
    private void observe(Credentials cred, QualitySummary summary) {
        if (summary == null) {
            return;
        }
        observe(summary
                .withBackend(QualitySummary.Backend.fromBackendId(cred.backendId()))
                .withNat(lastNat));
    }

    private void observe(QualitySummary summary) {
        if (summary == null) {
            return;
        }
        try {
            quality.record(summary);
        } catch (RuntimeException ignored) {
            // 遥测不影响建联。
        }
    }

    private static void closeAll(List<AgentProcess> processes) {
        for (AgentProcess proc : processes) {
            if (proc != null) {
                proc.close();
            }
        }
    }

    private void notifyClosed(List<Ready> ready) {
        for (Ready item : ready) {
            notifyClosed(item);
        }
    }

    private void notifyClosed(Ready ready) {
        if (listener != null && ready != null) {
            listener.onTunnelClosed(ready.cred, ready.event.port());
        }
    }

    private static String shortId(String value) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(Charset.forName("UTF-8")));
            StringBuilder out = new StringBuilder(12);
            for (int i = 0; i < 6; i++) {
                out.append(String.format("%02x", hash[i]));
            }
            return out.toString();
        } catch (NoSuchAlgorithmException e) {
            // Java 实现必须提供 SHA-256。
            throw new IllegalStateException(e);
        }
    }
}
