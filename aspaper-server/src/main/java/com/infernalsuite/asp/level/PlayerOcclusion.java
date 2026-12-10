package com.infernalsuite.asp.level;

import com.mojang.logging.LogUtils;
import com.sun.management.ThreadMXBean;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import java.lang.management.ManagementFactory;
import java.util.ArrayDeque;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.SlabBlock;
import net.minecraft.world.level.block.StairBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;

/** One FIFO per ChunkMap. Only the server tick thread touches the queue or reads block shapes. */
public final class PlayerOcclusion {
    public static final boolean ENABLED = Boolean.parseBoolean(System.getProperty("bomisu.antiEsp", "true"));
    private static final boolean METRICS = Boolean.getBoolean("bomisu.antiEsp.metrics");
    private static final int REPORT_TICKS = 100;
    private static final ThreadMXBean ALLOCATIONS = METRICS ? ManagementFactory.getPlatformMXBean(ThreadMXBean.class) : null;
    private static final int MAX_PAIRS = 128;
    private static final long BUDGET_NANOS = 1_500_000;
    private static final double STAY_VISIBLE_MARGIN = 0.32;
    private static final int HIDE_DELAY_TICKS = 3;

    private final Long2ObjectOpenHashMap<Pair> pairs = new Long2ObjectOpenHashMap<>();
    private final ArrayDeque<Pair> pending = new ArrayDeque<>();
    private final java.util.ArrayList<Pair> parallelBatch = new java.util.ArrayList<>();
    private final java.util.concurrent.atomic.AtomicInteger atomicRays = new java.util.concurrent.atomic.AtomicInteger();
    // Hash collisions only cause extra checks. No chunk references are retained.
    private final long[] changes = new long[4096];
    private long revision;
    private int tick;
    private int checks;
    private long spent;
    private int rays;
    private long candidates;
    private long geometryChecks;
    private long geometryNanos;
    private long geometryBytes;
    private boolean allocationUnavailable;
    private long tickWorkNanos;
    private long peakWorkNanos;
    private int peakBacklog;
    private long workNanos;

    private static final class Pair {
        final ServerPlayer viewer;
        final ServerPlayer target;
        final long key;
        int lastCandidate;
        int checked;
        boolean queued;
        boolean visible;
        boolean paired;
        boolean nameVisible;
        int coveredSince = -1;
        long revision;
        Vec3 eye;
        AABB box;
        AABB corridor;
        int minX, maxX, minZ, maxZ;

        Pair(ServerPlayer viewer, ServerPlayer target, long key) {
            this.viewer = viewer;
            this.target = target;
            this.key = key;
        }
    }

    private static int bucket(int chunkX, int chunkZ) {
        return (chunkX & 63) | ((chunkZ & 63) << 6);
    }

    public void invalidateChunk(int x, int z) {
        changes[bucket(x, z)] = ++revision;
    }

    public static boolean changesOcclusion(BlockState oldState, BlockState newState) {
        if (oldState.isSolidRender() || newState.isSolidRender()) return oldState.isSolidRender() != newState.isSolidRender();
        return partialOccluder(oldState) || partialOccluder(newState);
    }

    private boolean unchanged(Pair pair) {
        if (pair.revision != revision) {
            for (int x = pair.minX; x <= pair.maxX; ++x) {
                for (int z = pair.minZ; z <= pair.maxZ; ++z) {
                    if (changes[bucket(x, z)] > pair.revision) return false;
                }
            }
            pair.revision = revision;
        }
        return true;
    }

    /** Called only after vanilla, chunk and plugin visibility checks have succeeded. */
    public boolean visible(ServerPlayer viewer, ServerPlayer target) {
        if (!METRICS) return evaluate(viewer, target);
        ++candidates;
        long start = System.nanoTime();
        boolean result = evaluate(viewer, target);
        tickWorkNanos += System.nanoTime() - start;
        return result;
    }

    private static long key(ServerPlayer viewer, ServerPlayer target) {
        return ((long) viewer.getId() << 32) | Integer.toUnsignedLong(target.getId());
    }

    private static boolean sameView(Pair pair, ServerPlayer viewer, AABB box) {
        return pair.eye.x == viewer.getX() && pair.eye.y == viewer.getEyeY() && pair.eye.z == viewer.getZ() && box.equals(pair.box);
    }

    private static boolean insideCorridor(Pair pair, ServerPlayer viewer, AABB box) {
        return pair.corridor != null && pair.corridor.contains(viewer.getX(), viewer.getEyeY(), viewer.getZ()) && pair.corridor.intersects(box);
    }

    public void pairingChanged(ServerPlayer viewer, ServerPlayer target, boolean paired) {
        Pair pair = pairs.get(key(viewer, target));
        if (pair != null) {
            pair.paired = paired;
            if (!paired) {
                pair.eye = null; // A later spawn must not reuse the wider "stay visible" sample.
                pair.corridor = null;
                pair.coveredSince = -1;
            }
        }
        if (pair != null || !paired) viewer.level().getWaypointManager().refreshTrackedPlayer(viewer, target);
    }

    /** Waypoints update separately from (sometimes before) the tracker. Never grant sight here. */
    public boolean permitsWaypoint(ServerPlayer viewer, ServerPlayer target) {
        Pair pair = pairs.get(key(viewer, target));
        if (pair == null || pair.viewer != viewer || pair.target != target || !pair.paired) return false;
        return hasThroughWallName(viewer, target) || (pair.eye != null && pair.visible && unchanged(pair)
                && (sameView(pair, viewer, target.getBoundingBox()) || insideCorridor(pair, viewer, target.getBoundingBox())));
    }

    // Mirror the vanilla 26.2 name-tag pass, assuming normal HUD and the viewer's eye as camera.
    // Use the viewer's scoreboard: Bukkit can send different team memberships to different clients.
    private static boolean hasThroughWallName(ServerPlayer viewer, ServerPlayer target) {
        if (target.isDiscrete()) return false;
        double range = target.getAttributeValue(Attributes.NAME_TAG_DISTANCE);
        if (target.distanceToSqr(viewer.getX(), viewer.getEyeY(), viewer.getZ()) >= range * range) return false;
        var scoreboard = viewer.getBukkitEntity().getScoreboard().getHandle();
        var team = scoreboard.getPlayersTeam(target.getScoreboardName());
        if (team == null) return !target.isInvisible() && !target.isVehicle();
        var viewerTeam = scoreboard.getPlayersTeam(viewer.getScoreboardName());
        boolean allied = team.isAlliedTo(viewerTeam);
        if (target.isInvisible() && !(allied && team.canSeeFriendlyInvisibles())) return false;
        return switch (team.getNameTagVisibility()) {
            case ALWAYS -> true;
            case NEVER -> false;
            case HIDE_FOR_OTHER_TEAMS -> viewerTeam == null || allied;
            case HIDE_FOR_OWN_TEAM -> !allied;
        };
    }

    private boolean evaluate(ServerPlayer viewer, ServerPlayer target) {
        long key = key(viewer, target);
        Pair pair = pairs.get(key);
        if (pair == null || pair.viewer != viewer || pair.target != target) {
            pair = new Pair(viewer, target, key);
            pairs.put(key, pair);
        }
        boolean continuous = tick - pair.lastCandidate <= 1;
        pair.lastCandidate = tick;
        pair.nameVisible = hasThroughWallName(viewer, target);
        if (pair.nameVisible) {
            pair.coveredSince = -1;
            pair.eye = null; // Require fresh geometry when the name disappears.
            pair.corridor = null;
            pair.visible = false;
            return true;
        }
        if (geometryVisible(pair, continuous)) {
            pair.coveredSince = -1;
            return true;
        }
        if (!pair.paired || !continuous) {
            pair.coveredSince = -1;
            return false;
        }
        // Only delay removing an existing pairing. Never grant a new spawn based on grace.
        if (pair.coveredSince < 0) pair.coveredSince = tick;
        return tick - pair.coveredSince < HIDE_DELAY_TICKS;
    }

    private boolean geometryVisible(Pair pair, boolean continuous) {
        ServerPlayer viewer = pair.viewer;
        ServerPlayer target = pair.target;
        AABB box = target.getBoundingBox();
        // Also expire staggered samples for bulk chunk editors that bypass setBlockState.
        int maxAge = 80 + (Long.hashCode(pair.key) & 63);
        if (continuous && pair.eye != null && tick - pair.checked < maxAge && unchanged(pair)) {
            if (sameView(pair, viewer, box)) return pair.visible;
            // Both the eye and some part of the target are still inside the same
            // convex, verified empty region. A small step need not cost another ray.
            if (insideCorridor(pair, viewer, box)) return true;
            if (!pair.visible && viewer.distanceToSqr(target) > 32 * 32 && tick - pair.checked < 5) return false;
        }
        if ((pair.eye != null || pair.paired) && !pair.queued && hasBudget()) {
            // Service the previous tick's FIFO first, then use spare budget immediately
            // for a corner peek, closing door, or movement out of a verified corridor.
            check(viewer.level(), pair);
            return pair.visible;
        }
        // Budget pressure isn't evidence of a wall. Keep existing pairings until the FIFO
        // actually checks them, but don't grant a spawn or waypoint on a stale sample.
        pair.eye = null;
        pair.visible = false;
        pair.corridor = null;
        if (!pair.queued) {
            pair.queued = true;
            pending.addLast(pair);
        }
        return pair.paired;
    }

    private boolean hasBudget() {
        double scale = BomisuMsptGovernor.occlusionBudgetScale();
        if (scale <= 0.0) return false;
        return checks < Math.max(1, (int) (MAX_PAIRS * scale)) && spent < (long) (BUDGET_NANOS * scale);
    }

    private void checkGeometry(ServerLevel level, Pair pair) {
        pair.eye = pair.viewer.getEyePosition();
        pair.box = pair.target.getBoundingBox();
        // Reveal at the real silhouette, not at a predicted future position. Only players
        // already on the client have a wider exit threshold to absorb jitter at a corner.
        AABB sample = pair.paired ? pair.box.inflate(STAY_VISIBLE_MARGIN, 0, STAY_VISIBLE_MARGIN).expandTowards(0, 0.06, 0) : pair.box;
        pair.visible = hasSight(level, pair.eye, sample);
        pair.corridor = pair.visible ? clearCorridor(level, pair.eye, pair.box.getCenter()) : null;
        // Include the silhouette margin and all adjacent cells consulted for the 2x2 cover.
        pair.minX = Mth.floor(Math.min(pair.eye.x, pair.box.minX) - 2) >> 4;
        pair.maxX = Mth.floor(Math.max(pair.eye.x, pair.box.maxX) + 2) >> 4;
        pair.minZ = Mth.floor(Math.min(pair.eye.z, pair.box.minZ) - 2) >> 4;
        pair.maxZ = Mth.floor(Math.max(pair.eye.z, pair.box.maxZ) + 2) >> 4;
        if (pair.corridor != null) {
            pair.minX = Math.min(pair.minX, Mth.floor(pair.corridor.minX) >> 4);
            pair.maxX = Math.max(pair.maxX, Mth.ceil(pair.corridor.maxX) - 1 >> 4);
            pair.minZ = Math.min(pair.minZ, Mth.floor(pair.corridor.minZ) >> 4);
            pair.maxZ = Math.max(pair.maxZ, Mth.ceil(pair.corridor.maxZ) - 1 >> 4);
        }
        pair.revision = revision;
        pair.checked = tick;
    }

    private void check(ServerLevel level, Pair pair) {
        long bytesBefore = METRICS ? allocatedBytes() : -1;
        long start = System.nanoTime();
        checkGeometry(level, pair);
        ++checks;
        long elapsed = System.nanoTime() - start;
        spent += elapsed;
        if (METRICS) {
            ++geometryChecks;
            geometryNanos += elapsed;
            long bytesAfter = allocatedBytes();
            if (bytesBefore >= 0 && bytesAfter >= bytesBefore) geometryBytes += bytesAfter - bytesBefore;
            else allocationUnavailable = true;
        }
    }

    private static long allocatedBytes() {
        if (ALLOCATIONS == null || !ALLOCATIONS.isThreadAllocatedMemorySupported() || !ALLOCATIONS.isThreadAllocatedMemoryEnabled()) return -1;
        return ALLOCATIONS.getCurrentThreadAllocatedBytes();
    }

    private static AABB clearCorridor(ServerLevel level, Vec3 eye, Vec3 center) {
        AABB region = new AABB(eye, center).inflate(0.75, 0.25, 0.75);
        BlockPos min = BlockPos.containing(region.minX, region.minY, region.minZ);
        BlockPos max = BlockPos.containing(region.maxX, region.maxY, region.maxZ);
        int x0 = min.getX() >> 4, y0 = min.getY() >> 4, z0 = min.getZ() >> 4;
        int x1 = max.getX() >> 4, y1 = max.getY() >> 4, z1 = max.getZ() >> 4;
        if (y0 >= level.getMinSectionY() && y1 <= level.getMaxSectionY()
                && (long)(x1 - x0 + 1) * (y1 - y0 + 1) * (z1 - z0 + 1) <= 128) {
            boolean empty = true;
            search: for (int x = x0; x <= x1; x++) {
                for (int z = z0; z <= z1; z++) {
                    var chunk = level.getChunkSource().getChunkAtIfLoadedImmediately(x, z);
                    if (chunk == null) { empty = false; break search; }
                    for (int y = y0; y <= y1; y++) {
                        if (!chunk.getSection(chunk.getSectionIndexFromSectionY(y)).hasOnlyAir()) { empty = false; break search; }
                    }
                }
            }
            if (empty) return new AABB(x0 * 16, y0 * 16, z0 * 16, (x1 + 1) * 16, (y1 + 1) * 16, (z1 + 1) * 16);
        }
        if ((long)(1 + max.getX() - min.getX()) * (1 + max.getY() - min.getY()) * (1 + max.getZ() - min.getZ()) > 128) return null;
        for (BlockPos pos : BlockPos.betweenClosed(min, max)) {
            BlockState state = level.getBlockStateIfLoaded(pos);
            if (state == null || state.isSolidRender() || partialOccluder(state)) return null;
        }
        return region;
    }

    public void clear() {
        pairs.clear();
        pending.clear();
        parallelBatch.clear();
    }

    private boolean isStalePair(ServerLevel level, Pair pair) {
        return tick - pair.lastCandidate > 1
            || pair.viewer.isRemoved() || pair.target.isRemoved()
            || pair.viewer.level() != level || pair.target.level() != level;
    }

    public void beginTick(ServerLevel level) {
        ++tick;
        checks = 0;
        spent = 0;
        long start = System.nanoTime();
        if (METRICS) peakBacklog = Math.max(peakBacklog, pending.size());
        double budgetScale = BomisuMsptGovernor.occlusionBudgetScale();
        if (budgetScale <= 0.0) {
            if (tick % 20 == 0) pairs.values().removeIf(pair -> isStalePair(level, pair));
            if (METRICS) tickWorkNanos += System.nanoTime() - start;
            return;
        }
        int maxParallelPairs = Math.max(4, (int) (MAX_PAIRS * 4 * budgetScale));
        int maxSerialPairs = Math.max(1, (int) (MAX_PAIRS * budgetScale));
        long scaledBudgetNanos = (long) (BUDGET_NANOS * budgetScale);
        if (com.infernalsuite.asp.async.BomisuThreading.PARALLEL_ANTI_ESP && pending.size() >= 4) {
            parallelBatch.clear();
            int limit = Math.min(maxParallelPairs, pending.size());
            for (int i = 0; i < limit; ++i) {
                Pair pair = pending.removeFirst();
                pair.queued = false;
                if (pair.lastCandidate == tick - 1 && !pair.nameVisible && pair.viewer.level() == level && pair.target.level() == level
                        && !pair.viewer.isRemoved() && !pair.target.isRemoved()) {
                    parallelBatch.add(pair);
                }
            }
            if (!parallelBatch.isEmpty()) {
                long gStart = System.nanoTime();
                com.infernalsuite.asp.async.BomisuThreading.runParallel(parallelBatch.size(), 4, (from, to) -> {
                    for (int i = from; i < to; ++i) checkGeometry(level, parallelBatch.get(i));
                });
                long gElapsed = System.nanoTime() - gStart;
                checks += parallelBatch.size();
                spent += gElapsed;
                if (METRICS) {
                    geometryChecks += parallelBatch.size();
                    geometryNanos += gElapsed;
                }
                parallelBatch.clear();
            }
        } else {
            int count = Math.min(maxSerialPairs, pending.size());
            for (int i = 0; i < count; ++i) {
                Pair pair = pending.removeFirst();
                pair.queued = false;
                if (pair.lastCandidate == tick - 1 && !pair.nameVisible && pair.viewer.level() == level && pair.target.level() == level
                        && !pair.viewer.isRemoved() && !pair.target.isRemoved()) {
                    check(level, pair);
                }
                if (System.nanoTime() - start >= scaledBudgetNanos) break;
            }
        }
        // The tracker stops visiting disconnected players and out-of-range/vanished pairs.
        // Sweep entries too, including hidden pairs that were never added to seenBy.
        if (tick % 20 == 0) pairs.values().removeIf(pair -> isStalePair(level, pair));
        if (METRICS) tickWorkNanos += System.nanoTime() - start;
    }

    public void endTick(ServerLevel level) {
        if (!METRICS) return;
        workNanos += tickWorkNanos;
        peakWorkNanos = Math.max(peakWorkNanos, tickWorkNanos);
        tickWorkNanos = 0;
        peakBacklog = Math.max(peakBacklog, pending.size());
        if (tick % REPORT_TICKS == 0) {
            int totalRays = rays + atomicRays.getAndSet(0);
            LogUtils.getLogger().info("Anti-ESP {} ticks={} candidates={} checks={} rays={} workMs={} avgMsPerTick={} maxMsPerTick={} geometryMs={} geometryAllocatedBytes={} cachedPairs={} backlog={} maxBacklog={}",
                    level.dimension().identifier(), REPORT_TICKS, candidates, geometryChecks, totalRays, workNanos / 1e6,
                    workNanos / (1e6 * REPORT_TICKS), peakWorkNanos / 1e6, geometryNanos / 1e6,
                    allocationUnavailable ? "n/a" : Long.toString(geometryBytes), pairs.size(), pending.size(), peakBacklog);
            candidates = 0;
            geometryChecks = 0;
            rays = 0;
            workNanos = 0;
            peakWorkNanos = 0;
            geometryNanos = 0;
            geometryBytes = 0;
            allocationUnavailable = false;
            peakBacklog = 0;
        }
    }

    private boolean hasSight(ServerLevel level, Vec3 eye, AABB box) {
        if (box.contains(eye) || clear(level, eye, box.getCenter())) return true;
        // Top/bottom silhouette and both flanks, independent of the viewer's yaw (F5).
        for (int height = 0; height < 3; ++height) {
            double y = switch (height) {
                case 0 -> box.maxY - 0.001;
                case 1 -> (box.maxY + box.minY) * 0.5;
                default -> box.minY + 0.001;
            };
            for (int corner = 0; corner < 4; ++corner) {
                double x = (corner & 1) == 0 ? box.minX + 0.001 : box.maxX - 0.001;
                double z = (corner & 2) == 0 ? box.minZ + 0.001 : box.maxZ - 0.001;
                if (clear(level, eye, new Vec3(x, y, z))) return true;
            }
        }
        return false;
    }

    private boolean clear(ServerLevel level, Vec3 eye, Vec3 end) {
        if (METRICS) atomicRays.incrementAndGet();
        return BlockGetter.traverseBlocks(eye, end, level, (world, pos) -> {
            BlockState state = world.getBlockStateIfLoaded(pos);
            if (state == null) return false; // No visibility grant through unknown terrain.
            if (state.isSolidRender() || partialOccluder(state)) {
                VoxelShape shape = state.isSolidRender() ? Shapes.block() : state.getShape(world, pos);
                var hit = shape.clip(eye, end, pos);
                if (hit != null && inCoverPanel(world, pos, shape, hit.getDirection())) return false;
            }
            return null; // Glass, glass panes, water and other non-opaque blocks.
        }, world -> true);
    }

    /** One of the four possible 2x2 squares containing the struck face must be complete. */
    private static boolean inCoverPanel(ServerLevel level, BlockPos pos, VoxelShape shape, Direction face) {
        if (!spansFace(shape, face)) return false;
        Direction across = face.getAxis() == Direction.Axis.X ? Direction.SOUTH : Direction.EAST;
        Direction up = face.getAxis() == Direction.Axis.Y ? Direction.SOUTH : Direction.UP;
        boolean above = panelCell(level, pos.relative(up), face);
        boolean below = panelCell(level, pos.relative(up, -1), face);
        if (!above && !below) return false;
        for (int sign = -1; sign <= 1; sign += 2) {
            BlockPos side = pos.relative(across, sign);
            if (panelCell(level, side, face)
                    && ((above && panelCell(level, side.relative(up), face))
                    || (below && panelCell(level, side.relative(up, -1), face)))) return true;
        }
        return false;
    }

    private static boolean panelCell(ServerLevel level, BlockPos pos, Direction face) {
        BlockState state = level.getBlockStateIfLoaded(pos);
        return state != null && (state.isSolidRender() || (partialOccluder(state) && spansFace(state.getShape(level, pos), face)));
    }

    private static boolean spansFace(VoxelShape shape, Direction face) {
        return shape == Shapes.block() || Block.isFaceFull(shape, face) || Block.isFaceFull(shape, face.getOpposite());
    }

    private static boolean partialOccluder(BlockState state) {
        return state.getBlock() instanceof SlabBlock || state.getBlock() instanceof StairBlock || state.getBlock() instanceof DoorBlock;
    }
}
