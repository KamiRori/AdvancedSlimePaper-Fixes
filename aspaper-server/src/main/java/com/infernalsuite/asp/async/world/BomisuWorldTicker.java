package com.infernalsuite.asp.async.world;

import com.infernalsuite.asp.async.BomisuThreading;
import com.mojang.logging.LogUtils;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import net.minecraft.CrashReport;
import net.minecraft.ReportedException;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.profiling.Profiler;
import net.minecraft.util.profiling.ProfilerFiller;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.HopperBlockEntity;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

/**
 * Level 2 multithreading: SparklyPaper-style parallel world ticking with a strict per-tick barrier
 * and deferred cross-world transfer queue (opt-in via {@code -Dbomisu.parallelWorlds=true}).
 */
public final class BomisuWorldTicker {
    private static final Logger LOGGER = LogUtils.getClassLogger();
    private static final ThreadLocal<@Nullable ServerLevel> CURRENT_WORLD = new ThreadLocal<>();
    private static final ConcurrentLinkedQueue<Runnable> POST_WORLD_TICK_QUEUE = new ConcurrentLinkedQueue<>();
    private static volatile boolean inParallelTick = false;

    private BomisuWorldTicker() {}

    public static boolean isInParallelWorldTick() {
        return inParallelTick;
    }

    public static @Nullable ServerLevel currentTickingWorld() {
        return CURRENT_WORLD.get();
    }

    /** Returns true when executing inside a parallel world tick and touching a different level. */
    public static boolean isCrossWorldAccess(final @Nullable Level targetLevel) {
        if (!inParallelTick || targetLevel == null) {
            return false;
        }
        final ServerLevel owned = CURRENT_WORLD.get();
        return owned != null && owned != targetLevel;
    }

    /** Queues a cross-world operation to run on the main server thread immediately after the world barrier. */
    public static void deferPostWorldTick(final Runnable task) {
        POST_WORLD_TICK_QUEUE.add(task);
    }

    public static void drainPostWorldTickQueue() {
        Runnable task;
        int safety = 0;
        while ((task = POST_WORLD_TICK_QUEUE.poll()) != null) {
            try {
                task.run();
            } catch (Throwable t) {
                LOGGER.error("Failed to run deferred post-world-tick task", t);
            }
            if (++safety >= 16384) {
                LOGGER.warn("Post-world-tick queue exceeded 16384 tasks in one tick; deferring remainder");
                break;
            }
        }
    }

    public static void tickLevels(
        final MinecraftServer server,
        final Iterable<ServerLevel> allLevels,
        final BooleanSupplier haveTime
    ) {
        final boolean hasPhysicsEvent = org.bukkit.event.block.BlockPhysicsEvent.getHandlerList().getRegisteredListeners().length > 0;
        final boolean hasEntityMoveEvent = io.papermc.paper.event.entity.EntityMoveEvent.getHandlerList().getRegisteredListeners().length > 0;
        final boolean hasInvMoveListeners = org.bukkit.event.inventory.InventoryMoveItemEvent.getHandlerList().getRegisteredListeners().length > 0;

        if (!BomisuThreading.PARALLEL_WORLDS || BomisuThreading.WORLD_TICK_POOL == null) {
            final ProfilerFiller profiler = Profiler.get();
            for (ServerLevel level : allLevels) {
                prepareLevelFlags(level, hasPhysicsEvent, hasEntityMoveEvent, hasInvMoveListeners);
                profiler.push(() -> level + " " + level.dimension().identifier());
                profiler.push("tick");
                tickSingleLevel(level, haveTime);
                profiler.pop();
                profiler.pop();
                level.explosionDensityCache.clear();
            }
            return;
        }

        final List<ServerLevel> levels = new ArrayList<>();
        for (ServerLevel level : allLevels) {
            prepareLevelFlags(level, hasPhysicsEvent, hasEntityMoveEvent, hasInvMoveListeners);
            levels.add(level);
        }

        if (levels.isEmpty()) {
            return;
        }
        if (levels.size() == 1) {
            final ServerLevel only = levels.get(0);
            final ProfilerFiller profiler = Profiler.get();
            profiler.push(() -> only + " " + only.dimension().identifier());
            profiler.push("tick");
            tickSingleLevel(only, haveTime);
            profiler.pop();
            profiler.pop();
            only.explosionDensityCache.clear();
            return;
        }

        final int workerCount = levels.size() - 1;
        final CountDownLatch latch = new CountDownLatch(workerCount);
        final AtomicReference<ReportedException> failure = new AtomicReference<>();

        inParallelTick = true;
        try {
            for (int i = 1; i < levels.size(); i++) {
                final ServerLevel level = levels.get(i);
                BomisuThreading.WORLD_TICK_POOL.execute(() -> {
                    CURRENT_WORLD.set(level);
                    try {
                        tickSingleLevel(level, haveTime);
                    } catch (ReportedException re) {
                        failure.compareAndSet(null, re);
                    } catch (Throwable t) {
                        CrashReport report = CrashReport.forThrowable(t, "Exception ticking world");
                        level.fillReportDetails(report);
                        failure.compareAndSet(null, new ReportedException(report));
                    } finally {
                        level.explosionDensityCache.clear();
                        CURRENT_WORLD.remove();
                        latch.countDown();
                    }
                });
            }

            // Coordinator thread ticks world 0 (typically overworld)
            final ServerLevel primary = levels.get(0);
            CURRENT_WORLD.set(primary);
            final ProfilerFiller profiler = Profiler.get();
            profiler.push(() -> primary + " " + primary.dimension().identifier());
            profiler.push("tick");
            try {
                tickSingleLevel(primary, haveTime);
            } catch (ReportedException re) {
                failure.compareAndSet(null, re);
            } catch (Throwable t) {
                CrashReport report = CrashReport.forThrowable(t, "Exception ticking world");
                primary.fillReportDetails(report);
                failure.compareAndSet(null, new ReportedException(report));
            } finally {
                profiler.pop();
                profiler.pop();
                primary.explosionDensityCache.clear();
                CURRENT_WORLD.remove();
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
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        } finally {
            inParallelTick = false;
        }

        final ReportedException err = failure.get();
        if (err != null) {
            throw err;
        }

        drainPostWorldTickQueue();
    }

    private static void prepareLevelFlags(
        final ServerLevel level,
        final boolean hasPhysicsEvent,
        final boolean hasEntityMoveEvent,
        final boolean hasInvMoveListeners
    ) {
        level.hasPhysicsEvent = hasPhysicsEvent;
        level.hasEntityMoveEvent = hasEntityMoveEvent;
        level.updateLagCompensationTick();
        final boolean skipHopper = level.paperConfig().hopper.disableMoveEvent || !hasInvMoveListeners;
        level.skipHopperEvents = skipHopper;
        HopperBlockEntity.skipHopperEvents = skipHopper;
    }

    private static void tickSingleLevel(final ServerLevel level, final BooleanSupplier haveTime) {
        try {
            level.tick(haveTime);
        } catch (Throwable t) {
            if (t instanceof ReportedException re) {
                throw re;
            }
            CrashReport report = CrashReport.forThrowable(t, "Exception ticking world");
            level.fillReportDetails(report);
            throw new ReportedException(report);
        }
    }
}
