package com.infernalsuite.asp.async;

import ca.spottedleaf.moonrise.common.util.TickThread;
import com.mojang.logging.LogUtils;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;

/** Central thread pool and feature-flag coordinator for Bomisu ASP 26.2 multithreading (Levels 1-3). */
public final class BomisuThreading {
    private static final Logger LOGGER = LogUtils.getClassLogger();
    private static final int CPUS = Math.max(2, Runtime.getRuntime().availableProcessors());

    // Level 1: Safe off-thread work (0-1% plugin risk)
    // Supports -Dbomisu.asyncChunkSend=auto|true|false (default: auto).
    // In "auto" mode, async chunk sending automatically yields to strict in-order synchronous sending
    // when a Netty-level anticheat/packet library (e.g. GrimAC, PacketEvents) is detected so that
    // Connection.pendingActions never stalls behind unready chunk packets while Netty transactions bypass it.
    private static final String ASYNC_CHUNK_SEND_RAW = System.getProperty("bomisu.asyncChunkSend", "auto").trim().toLowerCase(java.util.Locale.ROOT);
    private static final int ASYNC_MODE_FALSE = 0;
    private static final int ASYNC_MODE_TRUE = 1;
    private static final int ASYNC_MODE_AUTO = 2;
    private static final int ASYNC_CHUNK_SEND_MODE = "true".equals(ASYNC_CHUNK_SEND_RAW)
        ? ASYNC_MODE_TRUE
        : ("false".equals(ASYNC_CHUNK_SEND_RAW) ? ASYNC_MODE_FALSE : ASYNC_MODE_AUTO);
    public static final boolean ASYNC_CHUNK_SEND = ASYNC_CHUNK_SEND_MODE != ASYNC_MODE_FALSE;
    /** Anti-ESP chunk resends during gameplay stay synchronous by default to avoid mid-movement/PvP packet stalls. */
    public static final boolean ASYNC_STORAGE_FOG_RESEND = Boolean.parseBoolean(System.getProperty("bomisu.asyncStorageFogResend", "false"));
    /** Chunks within this Chebyshev chunk radius of the player are always sent synchronously. */
    private static final int ASYNC_CHUNK_MIN_DISTANCE = Math.max(0, Integer.getInteger("bomisu.asyncChunkMinDistance", 2));
    public static final boolean PARALLEL_ANTI_ESP = Boolean.parseBoolean(System.getProperty("bomisu.parallelAntiEsp", "true"));
    public static final boolean ASYNC_MOB_SPAWNING = Boolean.parseBoolean(System.getProperty("bomisu.asyncMobSpawning", "true"));
    public static final boolean ASYNC_PATHFINDING = Boolean.parseBoolean(System.getProperty("bomisu.asyncPathfinding", "true"));

    // Level 2: Parallel World Ticking (opt-in due to cross-world plugin assumptions)
    public static final boolean PARALLEL_WORLDS = Boolean.parseBoolean(System.getProperty("bomisu.parallelWorlds", "false"));

    // Level 3: Parallel Entity Tracker + Parallel Sensor Phase
    public static final boolean PARALLEL_TRACKER = Boolean.parseBoolean(System.getProperty("bomisu.parallelTracker", "true"));
    public static final boolean PARALLEL_SENSORS = Boolean.parseBoolean(System.getProperty("bomisu.parallelSensors", "true"));

    public static final boolean METRICS = Boolean.getBoolean("bomisu.async.metrics");

    private static final int WORKER_THREADS = Integer.getInteger("bomisu.workerThreads", Math.max(2, Math.min(8, CPUS - 2)));
    private static final int CHUNK_SEND_THREADS = Integer.getInteger("bomisu.chunkSendThreads", Math.max(2, Math.min(4, CPUS / 2)));
    private static final int PATHFIND_THREADS = Integer.getInteger("bomisu.pathfindThreads", Math.max(2, Math.min(4, CPUS / 3)));
    private static final int WORLD_TICK_THREADS = Integer.getInteger("bomisu.worldTickThreads", Math.max(2, Math.min(8, CPUS / 2)));

    public static final ThreadPoolExecutor CHUNK_SEND_POOL = ASYNC_CHUNK_SEND_MODE == ASYNC_MODE_TRUE
        ? createPool("Bomisu-ChunkSend", CHUNK_SEND_THREADS, 4096, false, Thread.NORM_PRIORITY)
        : null;
    private static volatile ThreadPoolExecutor lazyChunkSendPool = CHUNK_SEND_POOL;
    private static volatile boolean chunkSendShutdown = false;
    private static volatile int packetAnticheatState = 0; // 0 = unresolved, 1 = none, 2 = detected
    private static volatile String detectedPacketAnticheat = null;

    public static final ThreadPoolExecutor BARRIER_POOL = (PARALLEL_ANTI_ESP || PARALLEL_TRACKER || PARALLEL_SENSORS)
        ? createPool("Bomisu-Worker", WORKER_THREADS, 2048, true, Thread.NORM_PRIORITY)
        : null;

    public static final ExecutorService MOB_SPAWN_EXECUTOR = ASYNC_MOB_SPAWNING
        ? Executors.newSingleThreadExecutor(namedFactory("Bomisu-MobSpawn", true, Thread.NORM_PRIORITY - 1))
        : null;

    public static final ThreadPoolExecutor PATHFIND_POOL = ASYNC_PATHFINDING
        ? createPool("Bomisu-Pathfind", PATHFIND_THREADS, 256, true, Thread.NORM_PRIORITY - 1)
        : null;

    public static final ThreadPoolExecutor WORLD_TICK_POOL = PARALLEL_WORLDS
        ? createPool("Bomisu-WorldTick", WORLD_TICK_THREADS, 256, true, Thread.NORM_PRIORITY)
        : null;

    /** Tracks whether the current thread is a Bomisu barrier worker executing a world-frozen phase. */
    private static final ThreadLocal<Boolean> IN_BARRIER_PHASE = ThreadLocal.withInitial(() -> Boolean.FALSE);

    private BomisuThreading() {}

    @FunctionalInterface
    public interface RangeConsumer {
        void accept(int fromInclusive, int toExclusive);
    }

    public static boolean isInBarrierPhase() {
        return IN_BARRIER_PHASE.get();
    }

    public static int workerThreads() {
        return WORKER_THREADS;
    }

    public static ThreadPoolExecutor chunkSendPool() {
        ThreadPoolExecutor pool = lazyChunkSendPool;
        if (pool != null || ASYNC_CHUNK_SEND_MODE == ASYNC_MODE_FALSE || chunkSendShutdown) {
            return pool;
        }
        synchronized (BomisuThreading.class) {
            pool = lazyChunkSendPool;
            if (pool == null && !chunkSendShutdown) {
                pool = createPool("Bomisu-ChunkSend", CHUNK_SEND_THREADS, 4096, false, Thread.NORM_PRIORITY);
                lazyChunkSendPool = pool;
            }
            return pool;
        }
    }

    public static boolean useAsyncStorageFogResend() {
        return ASYNC_STORAGE_FOG_RESEND;
    }

    /**
     * Decides whether a chunk packet for {@code player} at {@code (chunkX, chunkZ)} should be encoded off-thread.
     * Near chunks (within {@code bomisu.asyncChunkMinDistance}, default 2) always send synchronously so join, respawn,
     * and teleport ground chunks never stall {@code Connection.pendingActions}.
     * In {@code auto} mode, if a packet-level anticheat/library (e.g. GrimAC, PacketEvents) is installed,
     * chunk sending falls back to strict synchronous Netty order to prevent transaction/GroundSpoof desync.
     */
    public static boolean useAsyncChunkSend(final net.minecraft.server.level.ServerPlayer player, final int chunkX, final int chunkZ) {
        if (ASYNC_CHUNK_SEND_MODE == ASYNC_MODE_FALSE || chunkSendShutdown) {
            return false;
        }
        if (player != null && ASYNC_CHUNK_MIN_DISTANCE > 0) {
            int dx = Math.abs(chunkX - player.chunkPosition().x());
            int dz = Math.abs(chunkZ - player.chunkPosition().z());
            if (dx <= ASYNC_CHUNK_MIN_DISTANCE && dz <= ASYNC_CHUNK_MIN_DISTANCE) {
                return false;
            }
        }
        if (ASYNC_CHUNK_SEND_MODE == ASYNC_MODE_AUTO && hasPacketAnticheat()) {
            return false;
        }
        ThreadPoolExecutor pool = chunkSendPool();
        return pool != null && !pool.isShutdown();
    }

    public static String asyncChunkSendSummary() {
        if (ASYNC_CHUNK_SEND_MODE == ASYNC_MODE_FALSE) {
            return "OFF (forced)";
        }
        if (ASYNC_CHUNK_SEND_MODE == ASYNC_MODE_TRUE) {
            return "ON (forced, near<=" + ASYNC_CHUNK_MIN_DISTANCE + " sync, fogResend=" + (ASYNC_STORAGE_FOG_RESEND ? "async" : "sync") + ")";
        }
        if (hasPacketAnticheat()) {
            return "AUTO->SYNC (wykryto " + detectedPacketAnticheat + ", fogResend=" + (ASYNC_STORAGE_FOG_RESEND ? "async" : "sync") + ")";
        }
        return "AUTO->ASYNC (dystans>" + ASYNC_CHUNK_MIN_DISTANCE + ", fogResend=" + (ASYNC_STORAGE_FOG_RESEND ? "async" : "sync") + ")";
    }

    private static boolean hasPacketAnticheat() {
        int state = packetAnticheatState;
        if (state != 0) {
            return state == 2;
        }
        try {
            org.bukkit.Server server = org.bukkit.Bukkit.getServer();
            if (server == null) {
                return false;
            }
            org.bukkit.plugin.PluginManager pm = server.getPluginManager();
            if (pm == null) {
                return false;
            }
            org.bukkit.plugin.Plugin[] plugins = pm.getPlugins();
            // Wait until plugins have loaded (or first server tick has run on a 0-plugin server) before caching.
            if (plugins.length == 0 && net.minecraft.server.MinecraftServer.currentTick <= 0) {
                return false;
            }
            String found = null;
            for (org.bukkit.plugin.Plugin plugin : plugins) {
                if (plugin == null) continue;
                String name = plugin.getName();
                if (name == null) continue;
                String lower = name.toLowerCase(java.util.Locale.ROOT);
                if (lower.equals("grimac") || lower.startsWith("grim") || lower.equals("packetevents")
                        || lower.equals("polarloader") || lower.equals("intave") || lower.equals("matrix")
                        || lower.equals("vulcan")) {
                    found = name;
                    break;
                }
            }
            if (found != null) {
                detectedPacketAnticheat = found;
                packetAnticheatState = 2;
                LOGGER.info(
                    "[BomisuThreading] Detected packet-level plugin '{}' — using strict in-order synchronous chunk sending to prevent Netty transaction/GroundSpoof desync (override with -Dbomisu.asyncChunkSend=true|false)",
                    found
                );
                return true;
            }
            packetAnticheatState = 1;
            return false;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Runs {@code task} over {@code [0, count)} split into batches across {@link #BARRIER_POOL}.
     * The calling thread executes the final batch directly and blocks until all worker batches finish.
     */
    public static void runParallel(int count, int minBatch, RangeConsumer task) {
        if (count <= 0) return;
        if (BARRIER_POOL == null || count <= minBatch) {
            task.accept(0, count);
            return;
        }
        int maxBatches = Math.min(WORKER_THREADS + 1, (count + minBatch - 1) / minBatch);
        if (maxBatches <= 1) {
            task.accept(0, count);
            return;
        }
        int batchSize = (count + maxBatches - 1) / maxBatches;
        int workerCount = maxBatches - 1;
        CountDownLatch latch = new CountDownLatch(workerCount);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        int start = 0;
        for (int b = 0; b < workerCount; b++) {
            final int from = start;
            final int to = Math.min(count, from + batchSize);
            start = to;
            if (from >= to) {
                latch.countDown();
                continue;
            }
            BARRIER_POOL.execute(() -> {
                IN_BARRIER_PHASE.set(Boolean.TRUE);
                try {
                    task.accept(from, to);
                } catch (Throwable t) {
                    failure.compareAndSet(null, t);
                    LOGGER.error("Bomisu barrier worker failed on range [{}, {})", from, to, t);
                } finally {
                    IN_BARRIER_PHASE.set(Boolean.FALSE);
                    latch.countDown();
                }
            });
        }
        if (start < count) {
            IN_BARRIER_PHASE.set(Boolean.TRUE);
            try {
                task.accept(start, count);
            } catch (Throwable t) {
                failure.compareAndSet(null, t);
                LOGGER.error("Bomisu barrier caller failed on range [{}, {})", start, count, t);
            } finally {
                IN_BARRIER_PHASE.set(Boolean.FALSE);
            }
        }
        boolean interrupted = false;
        while (true) {
            try {
                latch.await();
                break;
            } catch (InterruptedException e) {
                interrupted = true;
            }
        }
        if (interrupted) Thread.currentThread().interrupt();
        Throwable err = failure.get();
        if (err instanceof RuntimeException re) throw re;
        if (err instanceof Error e) throw e;
        if (err != null) throw new RuntimeException("Parallel barrier phase failed", err);
    }

    public static void shutdown() {
        chunkSendShutdown = true;
        shutdownPool("Bomisu-ChunkSend", lazyChunkSendPool);
        shutdownPool("Bomisu-Worker", BARRIER_POOL);
        shutdownPool("Bomisu-MobSpawn", MOB_SPAWN_EXECUTOR);
        shutdownPool("Bomisu-Pathfind", PATHFIND_POOL);
        shutdownPool("Bomisu-WorldTick", WORLD_TICK_POOL);
    }

    private static void shutdownPool(String name, ExecutorService pool) {
        if (pool == null) return;
        pool.shutdown();
        try {
            if (!pool.awaitTermination(5, TimeUnit.SECONDS)) {
                LOGGER.warn("{} did not terminate in 5s, forcing shutdown", name);
                pool.shutdownNow();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            pool.shutdownNow();
        }
    }

    private static ThreadPoolExecutor createPool(String prefix, int threads, int queueCapacity, boolean tickThread, int priority) {
        ThreadPoolExecutor pool = new ThreadPoolExecutor(
            threads, threads, 30L, TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(queueCapacity),
            namedFactory(prefix, tickThread, priority),
            new ThreadPoolExecutor.CallerRunsPolicy()
        );
        pool.allowCoreThreadTimeOut(false);
        return pool;
    }

    private static ThreadFactory namedFactory(String prefix, boolean tickThread, int priority) {
        AtomicInteger ids = new AtomicInteger(1);
        return runnable -> {
            String name = prefix + "-" + ids.getAndIncrement();
            Thread thread = tickThread ? new TickThread(runnable, name) : new Thread(runnable, name);
            thread.setDaemon(true);
            thread.setPriority(priority);
            return thread;
        };
    }
}
