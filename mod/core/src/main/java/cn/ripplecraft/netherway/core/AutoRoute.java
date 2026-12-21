package cn.ripplecraft.netherway.core;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** 每个 READY 独立比速。只有后台线程可调用 check；列表点击只读有效期内的结果。 */
public final class AutoRoute {
    public interface Probe {
        long ping(String host, int port, int tunnelPort) throws IOException;
    }

    private static final int TIMEOUT_MS = 1800;
    private static final long VALID_NS = TimeUnit.SECONDS.toNanos(30);
    // DNS 不受 Socket 超时约束。限制线程数和总等待，不把阻塞传给游戏或无限排队。
    private static final ExecutorService POOL = new ThreadPoolExecutor(0, 4, 10, TimeUnit.SECONDS,
            new SynchronousQueue<Runnable>(), task -> {
                Thread t = new Thread(task, "netherway-route-ping");
                t.setDaemon(true);
                return t;
            });
    static final Probe MINECRAFT = AutoRoute::ping;
    private volatile Result last;

    private static final class Result {
        final String key;
        final long at = System.nanoTime();
        final long origin;
        final long direct;

        Result(Credentials cred, long origin, long direct) {
            this.key = cred.dedupKey();
            this.origin = origin;
            this.direct = direct;
        }

        boolean better() {
            return Timings.withinLimit(direct) && origin - direct >= Math.max(10L, (origin + 4) / 5);
        }
    }

    public boolean approved(Credentials cred) {
        if (InviteCode.isInviteOrigin(cred)) return true;
        Result r = last;
        return Timings.autoSwitch() && r != null && r.key.equals(cred.dedupKey())
                && System.nanoTime() - r.at < VALID_NS && r.better();
    }

    /** 同一预热的列表通知和救援紧邻发生，共享一轮结果。过期后由升级线程重测。 */
    public synchronized boolean check(Credentials cred, AgentEvent event, Probe probe, ClientBridge log) {
        if (InviteCode.isInviteOrigin(cred)) return true;
        if (!cred.hasOrigin() || event.port() <= 0 || !Timings.allowAutoRoute(cred, event)) return false;
        Result r = last;
        if (r == null || !r.key.equals(cred.dedupKey()) || System.nanoTime() - r.at >= TimeUnit.SECONDS.toNanos(3)) {
            r = measure(cred, event.port(), probe);
            last = r;
            if (log != null) log.info(L10n.tr("upgrade.compare", r.origin, r.direct));
        }
        return r.better();
    }

    // 两轮交叉验证，原入口取最快，直连取最慢，避免单次抖动导致玩家掉线。
    private static Result measure(Credentials cred, int port, Probe probe) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(TIMEOUT_MS);
        long origin = Long.MAX_VALUE;
        long direct = 0;
        for (int i = 0; i < 2; i++) {
            Future<Long> a = null;
            Future<Long> b = null;
            try {
                a = POOL.submit(() -> probe.ping(cred.originHost(), cred.originPort(), 0));
                b = POOL.submit(() -> probe.ping(cred.originHost(), cred.originPort(), port));
                long original = a.get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
                long tunnel = b.get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
                if (original <= 0 || tunnel <= 0) return new Result(cred, 0, 0);
                origin = Math.min(origin, original);
                direct = Math.max(direct, tunnel);
                if (!new Result(cred, origin, direct).better()) break;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return new Result(cred, 0, 0);
            } catch (ExecutionException | TimeoutException | RejectedExecutionException e) {
                return new Result(cred, 0, 0);
            } finally {
                if (a != null) a.cancel(true);
                if (b != null) b.cancel(true);
            }
        }
        return new Result(cred, origin, direct);
    }

    /** 两侧发送相同的 Minecraft status 握手，从建连后开始计时，避免原入口单独多算一次远端 TCP 握手。 */
    private static long ping(String host, int port, int tunnelPort) throws IOException {
        byte[] name = host.getBytes(StandardCharsets.UTF_8);
        if (name.length == 0 || name.length > 255) throw new IOException();
        ByteArrayOutputStream request = new ByteArrayOutputStream();
        writeLength(request, name.length + (name.length < 128 ? 6 : 7));
        request.write(0); // handshake
        request.write(5); // Minecraft 1.7.10
        writeLength(request, name.length);
        request.write(name);
        request.write(port >>> 8);
        request.write(port);
        request.write(1); // status
        request.write(1);
        request.write(0);
        InetAddress addr = InetAddress.getByName(tunnelPort == 0 ? host : "127.0.0.1");
        if (Thread.currentThread().isInterrupted()) throw new IOException();
        try (Socket socket = new Socket()) {
            socket.setSoTimeout(TIMEOUT_MS);
            socket.connect(new InetSocketAddress(addr, tunnelPort == 0 ? port : tunnelPort), TIMEOUT_MS);
            long start = System.nanoTime();
            request.writeTo(socket.getOutputStream());
            DataInputStream in = new DataInputStream(socket.getInputStream());
            int size = readLength(in);
            if (size < 4 || size > 131072 || in.readUnsignedByte() != 0) throw new IOException();
            int length = readLength(in);
            if (length < 2 || length + (length < 128 ? 2 : length < 16384 ? 3 : 4) != size) throw new IOException();
            byte[] json = new byte[length];
            in.readFully(json);
            String status = new String(json, StandardCharsets.UTF_8).trim();
            if (!status.startsWith("{") || !status.endsWith("}") || !status.contains("\"version\"")) {
                throw new IOException();
            }
            return Math.max(1, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
        }
    }

    private static void writeLength(ByteArrayOutputStream out, int n) {
        if (n >= 128) out.write(128 | (n & 127));
        out.write(n >= 128 ? n >>> 7 : n);
    }

    private static int readLength(DataInputStream in) throws IOException {
        int value = 0;
        for (int shift = 0; shift <= 14; shift += 7) {
            int next = in.readUnsignedByte();
            value |= (next & 127) << shift;
            if (next < 128) return value;
        }
        throw new IOException();
    }
}
