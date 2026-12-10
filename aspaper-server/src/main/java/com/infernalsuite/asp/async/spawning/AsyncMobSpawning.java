package com.infernalsuite.asp.async.spawning;

import ca.spottedleaf.moonrise.common.PlatformHooks;
import com.infernalsuite.asp.async.BomisuThreading;
import com.mojang.logging.LogUtils;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.NaturalSpawner;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

/**
 * Offloads {@link NaturalSpawner#createState} (entity scan + per-player mob counting) onto
 * {@link BomisuThreading#MOB_SPAWN_EXECUTOR} while keeping all actual mob spawns and Bukkit events
 * strictly on the world tick thread.
 */
public final class AsyncMobSpawning {
    private static final Logger LOGGER = LogUtils.getClassLogger();

    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicReference<@Nullable SpawnResult> readyResult = new AtomicReference<>();
    private NaturalSpawner.@Nullable SpawnState lastReadyState;
    private volatile boolean closed;

    public void clear() {
        this.closed = true;
        this.readyResult.set(null);
        this.lastReadyState = null;
    }

    private record PlayerSnapshot(ServerPlayer[] players, int[] chunkX, int[] chunkZ, int[] tickDist) {}

    private record SpawnResult(NaturalSpawner.SpawnState state, ServerPlayer[] players, int[][] mobCounts) {}

    /**
     * Applies any completed background spawn state to the players and schedules the next async count.
     * Must be called on the world tick thread when {@code perPlayerMobSpawns} is enabled.
     */
    public NaturalSpawner.SpawnState tickAndSchedule(
        final ServerLevel level,
        final int chunkCount,
        final boolean spawnFriendlies,
        final boolean spawnEnemies,
        final NaturalSpawner.ChunkGetter chunkGetter
    ) {
        final List<ServerPlayer> currentPlayers = level.players();
        final SpawnResult completed = this.readyResult.getAndSet(null);

        if (completed != null) {
            this.lastReadyState = completed.state;
            for (int i = 0, len = currentPlayers.size(); i < len; i++) {
                final ServerPlayer player = currentPlayers.get(i);
                for (int j = 0; j < ServerPlayer.MOBCATEGORY_TOTAL_ENUMS; j++) {
                    player.mobCounts[j] = 0;
                    int newBackoff = player.mobBackoffCounts[j] - 1;
                    player.mobBackoffCounts[j] = Math.max(0, newBackoff);
                }
            }
            final ServerPlayer[] snapPlayers = completed.players;
            final int[][] counts = completed.mobCounts;
            for (int i = 0; i < snapPlayers.length; i++) {
                final ServerPlayer p = snapPlayers[i];
                if (p.level() == level && !p.isRemoved()) {
                    System.arraycopy(counts[i], 0, p.mobCounts, 0, ServerPlayer.MOBCATEGORY_TOTAL_ENUMS);
                }
            }
        } else {
            // Still decay backoff every tick even while async count is in flight
            for (int i = 0, len = currentPlayers.size(); i < len; i++) {
                final ServerPlayer player = currentPlayers.get(i);
                for (int j = 0; j < ServerPlayer.MOBCATEGORY_TOTAL_ENUMS; j++) {
                    int newBackoff = player.mobBackoffCounts[j] - 1;
                    player.mobBackoffCounts[j] = Math.max(0, newBackoff);
                }
            }
        }

        // First tick fallback: compute synchronously once so lastSpawnState is never null
        if (this.lastReadyState == null) {
            for (int i = 0, len = currentPlayers.size(); i < len; i++) {
                final ServerPlayer player = currentPlayers.get(i);
                for (int j = 0; j < ServerPlayer.MOBCATEGORY_TOTAL_ENUMS; j++) {
                    player.mobCounts[j] = 0;
                }
            }
            this.lastReadyState = NaturalSpawner.createState(chunkCount, level.getAllEntities(), chunkGetter, null, true);
        }

        if (!this.closed && (spawnFriendlies || spawnEnemies) && BomisuThreading.MOB_SPAWN_EXECUTOR != null && this.running.compareAndSet(false, true)) {
            final int playerCount = currentPlayers.size();
            final ServerPlayer[] snapPlayers = new ServerPlayer[playerCount];
            final int[] chunkX = new int[playerCount];
            final int[] chunkZ = new int[playerCount];
            final int[] tickDist = new int[playerCount];
            for (int i = 0; i < playerCount; i++) {
                final ServerPlayer p = currentPlayers.get(i);
                snapPlayers[i] = p;
                final ChunkPos cp = p.chunkPosition();
                chunkX[i] = cp.x();
                chunkZ[i] = cp.z();
                tickDist[i] = PlatformHooks.get().getTickViewDistance(p);
            }
            final PlayerSnapshot snapshot = new PlayerSnapshot(snapPlayers, chunkX, chunkZ, tickDist);
            // EntityLookup.getAll() returns a synchronized array copy, safe to iterate off-thread
            final Iterable<Entity> entitySnapshot = level.getAllEntities();

            try {
                BomisuThreading.MOB_SPAWN_EXECUTOR.execute(() -> {
                    try {
                        final SpawnResult result = computeAsync(chunkCount, entitySnapshot, chunkGetter, snapshot);
                        if (!this.closed) {
                            this.readyResult.set(result);
                        }
                    } catch (Throwable t) {
                        LOGGER.error("Bomisu async mob spawning failed for level {}", level.dimension().identifier(), t);
                    } finally {
                        this.running.set(false);
                    }
                });
            } catch (Throwable t) {
                this.running.set(false);
            }
        }

        return this.lastReadyState;
    }

    private static SpawnResult computeAsync(
        final int chunkCount,
        final Iterable<Entity> entities,
        final NaturalSpawner.ChunkGetter chunkGetter,
        final PlayerSnapshot snapshot
    ) {
        final int playerCount = snapshot.players.length;
        final int[][] counts = new int[playerCount][ServerPlayer.MOBCATEGORY_TOTAL_ENUMS];
        if (playerCount == 0) {
            final NaturalSpawner.SpawnState state = NaturalSpawner.createState(chunkCount, entities, chunkGetter, null, false, null);
            return new SpawnResult(state, snapshot.players, counts);
        }

        final int[] pChunkX = snapshot.chunkX;
        final int[] pChunkZ = snapshot.chunkZ;
        final int[] pDist = snapshot.tickDist;

        // Build coarse 4x4-chunk spatial buckets when there are many players so counting is O(entities)
        final Long2ObjectOpenHashMap<IntArrayList> buckets;
        if (playerCount > 24) {
            buckets = new Long2ObjectOpenHashMap<>(playerCount * 4);
            for (int i = 0; i < playerCount; i++) {
                final int d = pDist[i];
                final int minBx = (pChunkX[i] - d) >> 2;
                final int maxBx = (pChunkX[i] + d) >> 2;
                final int minBz = (pChunkZ[i] - d) >> 2;
                final int maxBz = (pChunkZ[i] + d) >> 2;
                for (int bx = minBx; bx <= maxBx; bx++) {
                    for (int bz = minBz; bz <= maxBz; bz++) {
                        final long key = (((long) bx) << 32) | (bz & 0xFFFFFFFFL);
                        IntArrayList list = buckets.get(key);
                        if (list == null) {
                            list = new IntArrayList(4);
                            buckets.put(key, list);
                        }
                        list.add(i);
                    }
                }
            }
        } else {
            buckets = null;
        }

        final NaturalSpawner.SpawnState state = NaturalSpawner.createState(
            chunkCount,
            entities,
            chunkGetter,
            null,
            true,
            (entity, chunk) -> {
                final int catIdx = entity.getType().getCategory().ordinal();
                final ChunkPos ec = chunk.getPos();
                final int ex = ec.x();
                final int ez = ec.z();
                if (buckets == null) {
                    for (int i = 0; i < playerCount; i++) {
                        final int d = pDist[i];
                        if (Math.abs(ex - pChunkX[i]) <= d && Math.abs(ez - pChunkZ[i]) <= d) {
                            counts[i][catIdx]++;
                        }
                    }
                } else {
                    final long key = (((long) (ex >> 2)) << 32) | ((ez >> 2) & 0xFFFFFFFFL);
                    final IntArrayList list = buckets.get(key);
                    if (list != null) {
                        final int[] raw = list.elements();
                        for (int k = 0, len = list.size(); k < len; k++) {
                            final int i = raw[k];
                            final int d = pDist[i];
                            if (Math.abs(ex - pChunkX[i]) <= d && Math.abs(ez - pChunkZ[i]) <= d) {
                                counts[i][catIdx]++;
                            }
                        }
                    }
                }
            }
        );

        return new SpawnResult(state, snapshot.players, counts);
    }
}
