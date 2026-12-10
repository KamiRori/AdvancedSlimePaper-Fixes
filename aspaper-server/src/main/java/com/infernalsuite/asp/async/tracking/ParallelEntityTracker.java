package com.infernalsuite.asp.async.tracking;

import ca.spottedleaf.moonrise.common.list.ReferenceList;
import ca.spottedleaf.moonrise.common.misc.NearbyPlayers;
import ca.spottedleaf.moonrise.patches.chunk_system.entity.ChunkSystemEntity;
import ca.spottedleaf.moonrise.patches.entity_tracker.EntityTrackerEntity;
import ca.spottedleaf.moonrise.patches.entity_tracker.EntityTrackerTrackedEntity;
import com.infernalsuite.asp.async.BomisuThreading;
import com.mojang.logging.LogUtils;
import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.FullChunkStatus;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import org.slf4j.Logger;

/**
 * Level 3.1 multithreading: 2-phase barrier-parallel entity tracker.
 * <p>
 * Phase A runs read-only visibility math (distance, Y-range, chunk-sent, vanish, and stale-player purge checks)
 * across {@link BomisuThreading#BARRIER_POOL}. Phase B applies all pairing additions/removals,
 * {@code PlayerTrackEntityEvent}, {@code PlayerOcclusion} evaluation, and {@code ServerEntity.sendChanges()}
 * strictly on the world tick thread.
 */
public final class ParallelEntityTracker {
    private static final Logger LOGGER = LogUtils.getClassLogger();
    private static final int MIN_PARALLEL_ENTITIES = 64;
    private static final int MIN_BATCH_SIZE = 32;

    private final WorkerBuffer[] buffers;

    public ParallelEntityTracker() {
        final int maxBatches = BomisuThreading.workerThreads() + 1;
        this.buffers = new WorkerBuffer[maxBatches];
        for (int i = 0; i < maxBatches; i++) {
            this.buffers[i] = new WorkerBuffer();
        }
    }

    public void clear() {
        for (WorkerBuffer buf : this.buffers) {
            buf.resetOnError();
        }
    }

    public static final class WorkerBuffer {
        final ArrayList<ChunkMap.TrackedEntity> toClear = new ArrayList<>(16);
        final ArrayList<ChunkMap.TrackedEntity> addTrackers = new ArrayList<>(32);
        final ArrayList<ServerPlayer> addPlayers = new ArrayList<>(32);
        final ArrayList<ChunkMap.TrackedEntity> removeTrackers = new ArrayList<>(32);
        final ArrayList<ServerPlayer> removePlayers = new ArrayList<>(32);
        final ArrayList<ChunkMap.TrackedEntity> occlusionTrackers = new ArrayList<>(32);
        final ArrayList<ServerPlayer> occlusionPlayers = new ArrayList<>(32);

        public void addClear(final ChunkMap.TrackedEntity tracker) {
            this.toClear.add(tracker);
        }

        public void addPairing(final ChunkMap.TrackedEntity tracker, final ServerPlayer player) {
            this.addTrackers.add(tracker);
            this.addPlayers.add(player);
        }

        public void addRemove(final ChunkMap.TrackedEntity tracker, final ServerPlayer player) {
            this.removeTrackers.add(tracker);
            this.removePlayers.add(player);
        }

        public void addOcclusionEval(final ChunkMap.TrackedEntity tracker, final ServerPlayer player) {
            this.occlusionTrackers.add(tracker);
            this.occlusionPlayers.add(player);
        }

        void applyAndClear() {
            for (int i = 0, len = this.toClear.size(); i < len; i++) {
                ((EntityTrackerTrackedEntity) this.toClear.get(i)).moonrise$clearPlayers();
            }
            this.toClear.clear();

            for (int i = 0, len = this.removeTrackers.size(); i < len; i++) {
                this.removeTrackers.get(i).removePlayer(this.removePlayers.get(i));
            }
            this.removeTrackers.clear();
            this.removePlayers.clear();

            for (int i = 0, len = this.addTrackers.size(); i < len; i++) {
                this.addTrackers.get(i).addPlayerDirect(this.addPlayers.get(i));
            }
            this.addTrackers.clear();
            this.addPlayers.clear();

            for (int i = 0, len = this.occlusionTrackers.size(); i < len; i++) {
                this.occlusionTrackers.get(i).updatePlayer(this.occlusionPlayers.get(i));
            }
            this.occlusionTrackers.clear();
            this.occlusionPlayers.clear();
        }

        void resetOnError() {
            this.toClear.clear();
            this.addTrackers.clear();
            this.addPlayers.clear();
            this.removeTrackers.clear();
            this.removePlayers.clear();
            this.occlusionTrackers.clear();
            this.occlusionPlayers.clear();
        }
    }

    public boolean tick(final ReferenceList<Entity> trackerEntities) {
        final int size = trackerEntities.size();
        if (!BomisuThreading.PARALLEL_TRACKER || BomisuThreading.BARRIER_POOL == null || size < MIN_PARALLEL_ENTITIES) {
            return false;
        }

        final Entity[] raw = trackerEntities.getRawDataUnchecked();
        final int maxBatches = Math.min(this.buffers.length, (size + MIN_BATCH_SIZE - 1) / MIN_BATCH_SIZE);
        if (maxBatches <= 1) {
            return false;
        }

        final int batchSize = (size + maxBatches - 1) / maxBatches;
        final int workerCount = maxBatches - 1;
        final CountDownLatch latch = new CountDownLatch(workerCount);
        final AtomicReference<Throwable> failure = new AtomicReference<>();

        int start = 0;
        for (int b = 0; b < workerCount; b++) {
            final int batchIdx = b;
            final int from = start;
            final int to = Math.min(size, from + batchSize);
            start = to;
            if (from >= to) {
                latch.countDown();
                continue;
            }
            final WorkerBuffer buf = this.buffers[batchIdx];
            BomisuThreading.BARRIER_POOL.execute(() -> {
                try {
                    scanRange(raw, from, to, buf);
                } catch (Throwable t) {
                    failure.compareAndSet(null, t);
                    LOGGER.error("ParallelEntityTracker worker failed on range [{}, {})", from, to, t);
                } finally {
                    latch.countDown();
                }
            });
        }

        if (start < size) {
            try {
                scanRange(raw, start, size, this.buffers[workerCount]);
            } catch (Throwable t) {
                failure.compareAndSet(null, t);
                LOGGER.error("ParallelEntityTracker caller failed on range [{}, {})", start, size, t);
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
        if (interrupted) {
            Thread.currentThread().interrupt();
        }

        final Throwable err = failure.get();
        if (err != null) {
            for (int b = 0; b < maxBatches; b++) {
                this.buffers[b].resetOnError();
            }
            if (err instanceof RuntimeException re) throw re;
            if (err instanceof Error e) throw e;
            throw new RuntimeException("ParallelEntityTracker failed", err);
        }

        // Phase B: apply all deltas strictly on the world tick thread
        for (int b = 0; b < maxBatches; b++) {
            this.buffers[b].applyAndClear();
        }

        // Send entity movement/metadata updates sequentially
        for (int i = 0; i < size; i++) {
            final Entity entity = raw[i];
            final ChunkMap.TrackedEntity tracker = ((EntityTrackerEntity) entity).moonrise$getTrackedEntity();
            if (tracker == null) {
                continue;
            }
            if (((EntityTrackerTrackedEntity) tracker).moonrise$hasPlayers()
                || ((ChunkSystemEntity) entity).moonrise$getChunkStatus().isOrAfter(FullChunkStatus.ENTITY_TICKING)) {
                tracker.serverEntity.sendChanges();
            }
        }

        return true;
    }

    private static void scanRange(final Entity[] raw, final int from, final int to, final WorkerBuffer buf) {
        for (int i = from; i < to; i++) {
            final Entity entity = raw[i];
            final ChunkMap.TrackedEntity tracker = ((EntityTrackerEntity) entity).moonrise$getTrackedEntity();
            if (tracker == null) {
                continue;
            }
            final NearbyPlayers.TrackedChunk chunk = ((ChunkSystemEntity) entity).moonrise$getChunkData().nearbyPlayers;
            tracker.collectParallelUpdates(chunk, buf);
        }
    }
}
