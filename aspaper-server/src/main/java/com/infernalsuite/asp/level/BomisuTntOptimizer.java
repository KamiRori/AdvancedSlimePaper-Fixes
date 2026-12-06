package com.infernalsuite.asp.level;

import ca.spottedleaf.moonrise.patches.collisions.ExplosionBlockCache;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.item.PrimedTnt;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.phys.AABB;
import org.bukkit.event.entity.EntityRemoveEvent;

/**
 * High-throughput TNT and explosion optimizer for Bomisu ASP 26.2.
 * <p>
 * Combines:
 * <ul>
 *   <li>Reusable thread-local explosion scratch buffers (eliminates per-explosion array &amp; map GC)</li>
 *   <li>Exact underwater / indestructible-origin early exit (skips all 1352 block rays when origin resistance stops every ray)</li>
 *   <li>Co-located PrimedTnt merging with preserved knockback scaling</li>
 *   <li>Per-tick explosion rate limiting (defers excess primed TNT by 1 tick instead of dropping TPS)</li>
 *   <li>Per-player explosion packet throttling (never drops knockback-bearing packets)</li>
 * </ul>
 */
public final class BomisuTntOptimizer {
    private static final int CHUNK_CACHE_SIZE = 16;
    private static final int DIRECT_CACHE_SIZE = 512;

    public static final class ExplosionScratch {
        public final Long2ObjectOpenHashMap<ExplosionBlockCache> blockCache = new Long2ObjectOpenHashMap<>(256);
        public final long[] chunkPosCache = new long[CHUNK_CACHE_SIZE];
        public final LevelChunk[] chunkCache = new LevelChunk[CHUNK_CACHE_SIZE];
        public final ExplosionBlockCache[] directMappedBlockCache = new ExplosionBlockCache[DIRECT_CACHE_SIZE];
        public final BlockPos.MutableBlockPos mutablePos = new BlockPos.MutableBlockPos();

        public void prepare() {
            this.blockCache.clear();
            Arrays.fill(this.chunkPosCache, ChunkPos.INVALID_CHUNK_POS);
            Arrays.fill(this.chunkCache, null);
            Arrays.fill(this.directMappedBlockCache, null);
        }

        public void releaseReferences() {
            this.blockCache.clear();
            Arrays.fill(this.chunkCache, null);
            Arrays.fill(this.directMappedBlockCache, null);
        }
    }

    private static final ThreadLocal<ArrayDeque<ExplosionScratch>> SCRATCH_POOL =
        ThreadLocal.withInitial(() -> new ArrayDeque<>(4));

    private BomisuTntOptimizer() {}

    public static ExplosionScratch borrowScratch() {
        if (!BomisuAntiEspConfig.tntEnabled() || !BomisuAntiEspConfig.tntReuseScratch()) {
            ExplosionScratch s = new ExplosionScratch();
            s.prepare();
            return s;
        }
        ArrayDeque<ExplosionScratch> pool = SCRATCH_POOL.get();
        ExplosionScratch scratch = pool.pollFirst();
        if (scratch == null) {
            scratch = new ExplosionScratch();
        }
        scratch.prepare();
        return scratch;
    }

    public static void returnScratch(ExplosionScratch scratch) {
        if (scratch == null) return;
        scratch.releaseReferences();
        if (!BomisuAntiEspConfig.tntEnabled() || !BomisuAntiEspConfig.tntReuseScratch()) {
            return;
        }
        ArrayDeque<ExplosionScratch> pool = SCRATCH_POOL.get();
        if (pool.size() < 4) {
            pool.addFirst(scratch);
        }
    }

    /**
     * Checks whether a PrimedTnt can merge nearby identical PrimedTnt entities (same fuse, power,
     * incendiary, portal flag, and nearly identical velocity) to avoid duplicate raycasts &amp; physics.
     */
    public static void tryMergeTnt(ServerLevel level, PrimedTnt self) {
        BomisuAntiEspConfig.Snapshot cfg = BomisuAntiEspConfig.get();
        if (!cfg.tntEnabled || !cfg.tntMergeEnabled) return;
        if (self.isRemoved() || self.bomisuMergeCount >= cfg.tntMergeMaxStack) return;

        int fuse = self.getFuse();
        // Run periodically (every 4 ticks) and once right before detonation to keep search overhead negligible
        if (fuse != 2 && (fuse & 3) != 0) return;

        double r = cfg.tntMergeRadius;
        AABB box = new AABB(
            self.getX() - r, self.getY() - r, self.getZ() - r,
            self.getX() + r, self.getY() + r, self.getZ() + r
        );
        List<PrimedTnt> nearby = level.getEntitiesOfClass(PrimedTnt.class, box, other ->
            other != self
                && !other.isRemoved()
                && other.getFuse() == fuse
                && other.explosionPower == self.explosionPower
                && other.isIncendiary == self.isIncendiary
                && other.bomisuUsedPortal() == self.bomisuUsedPortal()
                && other.getDeltaMovement().distanceToSqr(self.getDeltaMovement()) <= 0.01
        );
        if (nearby.isEmpty()) return;

        for (int i = 0, len = nearby.size(); i < len; i++) {
            PrimedTnt other = nearby.get(i);
            if (other.isRemoved()) continue;
            if (self.bomisuMergeCount + other.bomisuMergeCount > cfg.tntMergeMaxStack) continue;
            self.bomisuMergeCount += other.bomisuMergeCount;
            other.bomisuMergeCount = 0;
            other.discard(EntityRemoveEvent.Cause.MERGE);
            if (self.bomisuMergeCount >= cfg.tntMergeMaxStack) break;
        }
    }

    /**
     * Enforces per-tick TNT detonation budget. Returns false if this TNT should defer by 1 tick.
     */
    public static boolean tryAcquireExplosionSlot(ServerLevel level) {
        BomisuAntiEspConfig.Snapshot cfg = BomisuAntiEspConfig.get();
        if (!cfg.tntEnabled || cfg.tntMaxExplosionsPerTick <= 0) return true;
        if (level.bomisuTntExplosionsThisTick >= cfg.tntMaxExplosionsPerTick) {
            return false;
        }
        level.bomisuTntExplosionsThisTick++;
        return true;
    }

    /**
     * Checks whether a chain-reaction TNT block is allowed to spawn another PrimedTnt this tick.
     */
    public static boolean tryAcquireChainPrimeSlot(ServerLevel level) {
        BomisuAntiEspConfig.Snapshot cfg = BomisuAntiEspConfig.get();
        if (!cfg.tntEnabled || cfg.tntMaxChainPrimesPerTick <= 0) return true;
        if (level.bomisuTntChainPrimesThisTick >= cfg.tntMaxChainPrimesPerTick) {
            return false;
        }
        level.bomisuTntChainPrimesThisTick++;
        return true;
    }

    /**
     * Returns true if an explosion centered at {@code originResistance} cannot destroy any blocks
     * (e.g. underwater/lava/obsidian/bedrock origin where even max ray power <= originResistance).
     */
    public static boolean canSkipBlockRays(float originResistance, float radius, boolean fire) {
        if (!BomisuAntiEspConfig.tntEnabled() || !BomisuAntiEspConfig.tntUnderwaterFastExit()) return false;
        // Max initial ray power in vanilla is radius * (0.7F + 1.0F * 0.6F) = radius * 1.3F
        return !fire && originResistance >= radius * 1.3F;
    }
}
