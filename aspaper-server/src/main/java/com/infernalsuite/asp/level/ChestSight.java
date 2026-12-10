package com.infernalsuite.asp.level;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.lang.ref.WeakReference;
import java.util.BitSet;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.AbstractChestBlock;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.StainedGlassPaneBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.CollisionContext;

/** Per viewer. Only real chests and the clear sight lines through synthetic rock are exempt. */
public final class ChestSight {
    private static final java.util.concurrent.atomic.AtomicLong SKY_VERSION = new java.util.concurrent.atomic.AtomicLong();
    private static final Direction[] FACES = Direction.values();
    public static long skyVersion() { return SKY_VERSION.get(); }
    public static void skyChanged() { SKY_VERSION.incrementAndGet(); }

    public static final class Column {
        public final WeakReference<Column> selfRef = new WeakReference<>(this);
        final ChestSight owner;
        Vec3 eye;
        int lastScanTick;
        long revision;
        LongOpenHashSet exposed = new LongOpenHashSet();
        final Long2ObjectOpenHashMap<BlockState> skyVisible = new Long2ObjectOpenHashMap<>(2);
        final LongOpenHashSet watchedSkyChunks = new LongOpenHashSet(8);
        AABB skyEyes;
        long skyVersion;
        volatile boolean skyValid = true;
        boolean hasSky;
        DecoyView.Geometry decoyGeometry;
        AABB validEyes;

        Column(ChestSight owner) {
            this.owner = owner;
        }

        public void invalidateSky() {
            skyValid = false;
            owner.skyDirty = true;
            owner.allClean = false;
        }

        boolean needsScan(Vec3 position, long revision, int currentTick) {
            if (this.revision != revision) return true;
            if (hasSky && (!skyValid || skyVersion != ChestSight.skyVersion())) return true;
            if (decoyGeometry != null && !decoyGeometry.isValid()) return true;
            if (validEyes != null && validEyes.contains(position)) return false;
            if (eye == null) return true;
            if (position.equals(eye)) return false;
            // Pace small-step rescans on unproven distant columns; instant on block edits or >=1.5 block moves.
            return currentTick - lastScanTick >= 4 || position.distanceToSqr(eye) >= 2.25;
        }
    }

    private static final class Cursor {
        int x = Integer.MIN_VALUE, y, z;
        LevelChunkSection section;
        boolean synthetic;

        void reset() {
            x = Integer.MIN_VALUE;
            section = null;
            synthetic = false;
        }
    }

    private final Long2ObjectOpenHashMap<Column> columns = new Long2ObjectOpenHashMap<>();
    private final LongLinkedOpenHashSet queue = new LongLinkedOpenHashSet();
    private LongOpenHashSet scratch = new LongOpenHashSet();
    private final LongArrayList pathScratch = new LongArrayList();
    private final Cursor cursorScratch = new Cursor();
    private final LinkedHashSet<Long> refresh = new LinkedHashSet<>();
    private long revision;
    private boolean changed;
    private boolean allClean;
    private volatile boolean skyDirty;
    private boolean allHasSky;
    private long allSkyVersion;
    private DecoyView.Geometry allDecoyGeometry;
    private AABB allValidEyes;
    // Published sets aren't mutated, including while encoding a packet for an async caller.
    private volatile Map<Long, BitSet> cells = Map.of();

    public Map<Long, BitSet> snapshot() {
        return cells;
    }

    public static boolean contains(Map<Long, BitSet> cells, BlockPos pos) {
        BitSet section = cells.get(SectionPos.asLong(pos));
        return section != null && section.get(index(pos));
    }

    private static int index(BlockPos pos) {
        return (pos.getY() & 15) << 8 | (pos.getZ() & 15) << 4 | (pos.getX() & 15);
    }

    public static boolean chest(BlockState state) {
        return BomisuAntiEspConfig.isRaytraced(state);
    }

    public static boolean allows(Map<Long, BitSet> cells, BlockPos pos, BlockState state) {
        return contains(cells, pos) && exposable(state);
    }

    public static boolean exposable(BlockState state) {
        return chest(state) || !StorageFog.mask(state);
    }

    void invalidate() {
        ++revision;
        allClean = false;
    }

    void track(long key) {
        if (!columns.containsKey(key)) {
            columns.put(key, new Column(this));
            queue.add(key);
            allClean = false;
        }
    }

    void forget(long key) {
        var old = columns.remove(key);
        if (old != null) {
            queue.remove(key);
            changed |= !old.exposed.isEmpty();
            allClean = false;
        }
        refresh.remove(key);
    }

    public void clear() {
        columns.clear();
        queue.clear();
        scratch.clear();
        pathScratch.clear();
        cursorScratch.reset();
        refresh.clear();
        cells = Map.of();
        changed = false;
        allClean = false;
        skyDirty = false;
        allHasSky = false;
        allDecoyGeometry = null;
        allValidEyes = null;
    }

    void resetForConfigReload(ServerPlayer viewer) {
        columns.clear();
        queue.clear();
        refresh.clear();
        cursorScratch.reset();
        cells = Map.of();
        changed = false;
        allClean = false;
        allDecoyGeometry = null;
        allValidEyes = null;
        ++revision;
        var loader = viewer.moonrise$getChunkLoader();
        if (loader == null) return;
        var sentRaw = loader.getSentChunksRaw();
        var iter = sentRaw.iterator();
        while (iter.hasNext()) {
            long key = iter.nextLong();
            var chunk = viewer.level().getChunkSource().getChunkAtIfLoadedImmediately(ChunkPos.getX(key), ChunkPos.getZ(key));
            if (chunk != null) {
                viewer.connection.send(StorageFog.packet(viewer, chunk));
            }
        }
    }

    public void prepare(ServerPlayer viewer, LevelChunk chunk) {
        if (needsPacketRefresh(viewer, chunk)) refresh.remove(chunk.getPos().pack());
    }

    /** Scan before suppressing a redundant boundary resend; only delivery may consume pending refreshes. */
    boolean needsPacketRefresh(ServerPlayer viewer, LevelChunk chunk) {
        if (!viewer.level().getServer().isSameThread() || !BomisuMsptGovernor.isRaytraceAllowed()) return false;
        long key = chunk.getPos().pack();
        if (!columns.containsKey(key)) {
            boolean hasRaytraced = false;
            for (var section : chunk.getSections()) {
                if (section.fogRaytracePositions().length > 0) {
                    hasRaytraced = true;
                    break;
                }
            }
            if (hasRaytraced) track(key);
        }
        var column = columns.get(key);
        if (column != null && column.needsScan(viewer.getEyePosition(), revision, viewer.tickCount)) {
            scan(viewer, chunk, column);
            publish();
        }
        return refresh.contains(key);
    }

    void tick(ServerPlayer viewer) {
        computeTick(viewer);
        flushRefresh(viewer);
    }

    /** Safe to execute in a world-frozen parallel barrier; each viewer owns its own ChestSight instance. */
    void computeTick(ServerPlayer viewer) {
        if (!BomisuMsptGovernor.isRaytraceAllowed()) return;
        var loader = viewer.moonrise$getChunkLoader();
        if (loader == null) return;
        int currentTick = viewer.tickCount;
        if ((currentTick & 63) == 0) invalidate(); // Also recover from chunk loads and bulk edits without deltas.
        if (queue.isEmpty() && refresh.isEmpty()) return;
        Vec3 eye = viewer.getEyePosition();
        if (allClean && !skyDirty && refresh.isEmpty()
                && (!allHasSky || allSkyVersion == skyVersion())
                && (allDecoyGeometry == null || allDecoyGeometry.isValid())
                && allValidEyes != null && allValidEyes.contains(eye)) {
            return;
        }
        var sentRaw = loader.getSentChunksRaw();
        int remaining = Math.min(8, queue.size());
        while (remaining-- > 0) {
            long key = queue.removeFirstLong();
            if (!sentRaw.contains(key)) {
                forget(key);
                continue;
            }
            Column column = columns.get(key);
            if (column.needsScan(eye, revision, currentTick)) {
                var chunk = viewer.level().getChunkSource().getChunkAtIfLoadedImmediately(ChunkPos.getX(key), ChunkPos.getZ(key));
                if (chunk == null || !scan(viewer, chunk, column)) {
                    forget(key);
                    continue;
                }
            }
            queue.add(key);
        }
        publish();
        if (refresh.isEmpty() && !columns.isEmpty() && columns.size() <= 48) {
            updateCleanSummary(eye, currentTick);
        }
    }

    void flushRefresh(ServerPlayer viewer) {
        if (refresh.isEmpty()) return;
        var loader = viewer.moonrise$getChunkLoader();
        if (loader == null) return;
        var sentRaw = loader.getSentChunksRaw();
        for (int i = 0; i < 4 && !refresh.isEmpty(); i++) {
            long key = refresh.removeFirst();
            if (!sentRaw.contains(key)) continue;
            var chunk = viewer.level().getChunkSource().getChunkAtIfLoadedImmediately(ChunkPos.getX(key), ChunkPos.getZ(key));
            if (chunk != null) viewer.connection.send(StorageFog.packet(viewer, chunk));
        }
        if (refresh.isEmpty() && !columns.isEmpty() && columns.size() <= 48) {
            updateCleanSummary(viewer.getEyePosition(), viewer.tickCount);
        }
    }

    private void updateCleanSummary(Vec3 eye, int currentTick) {
        AABB bounds = null;
        DecoyView.Geometry geom = null;
        boolean hasSky = false;
        long skyVer = skyVersion();
        for (var column : columns.values()) {
            if (column.validEyes == null || column.needsScan(eye, revision, currentTick)) {
                allClean = false;
                return;
            }
            if (column.hasSky) {
                if (column.skyVersion != skyVer) {
                    allClean = false;
                    return;
                }
                hasSky = true;
            }
            if (column.decoyGeometry != null) {
                if (geom == null) geom = column.decoyGeometry;
                else if (geom != column.decoyGeometry) {
                    allClean = false;
                    return;
                }
            }
            bounds = bounds == null ? column.validEyes : bounds.intersect(column.validEyes);
        }
        if (bounds != null && bounds.contains(eye)) {
            allValidEyes = bounds;
            allDecoyGeometry = geom;
            allHasSky = hasSky;
            allSkyVersion = skyVer;
            skyDirty = false;
            allClean = true;
        } else {
            allClean = false;
        }
    }

    private boolean scan(ServerPlayer viewer, LevelChunk chunk, Column column) {
        Vec3 eye = viewer.getEyePosition();
        long version = skyVersion();
        if (!column.skyValid || column.skyVersion != version || column.skyEyes == null || !column.skyEyes.contains(eye)) {
            column.skyVisible.clear();
            column.watchedSkyChunks.clear();
            column.skyVersion = version;
            column.skyValid = true;
            int high = (StorageFog.effectiveSeaLevel(viewer.level()) + 47) & ~15;
            int w = eye.y >= high ? 16 : 8;
            int x = net.minecraft.util.Mth.floor(eye.x) & -w, y = net.minecraft.util.Mth.floor(eye.y) & ~7, z = net.minecraft.util.Mth.floor(eye.z) & -w;
            column.skyEyes = new AABB(x, y, z, x + w, y + 8, z + w);
        }
        SectionPos center = StorageFog.center(viewer);
        var exposed = scratch;
        exposed.clear();
        boolean found = false, allProven = true, usedSky = false;
        DecoyView.Geometry usedDecoy = null;
        int chunkX = chunk.getPos().x(), chunkZ = chunk.getPos().z();
        int baseX = chunkX << 4, baseZ = chunkZ << 4;
        int minSectionY = chunk.getMinSectionY();
        var sections = chunk.getSections();
        for (int sIdx = 0; sIdx < sections.length; sIdx++) {
            var section = sections[sIdx];
            short[] positions = section.fogRaytracePositions();
            if (positions.length == 0) continue;
            int sy = minSectionY + sIdx;
            int baseY = sy << 4;
            boolean nearSection = StorageFog.near(center, chunkX, sy, chunkZ);
            for (int pIdx = 0; pIdx < positions.length; pIdx++) {
                int local = positions[pIdx];
                int lx = local & 15, ly = local >> 8, lz = (local >> 4) & 15;
                BlockState state = section.getBlockState(lx, ly, lz);
                if (!chest(state)) continue;
                found = true;
                if (nearSection) continue;
                BlockPos pos = new BlockPos(baseX + lx, baseY + ly, baseZ + lz);
                if (viewer.decoyView.hidesChest(viewer, pos)) {
                    usedDecoy = viewer.decoyView.currentGeometry(viewer);
                    continue;
                }
                long packed = pos.asLong();
                boolean underground = StorageFog.deep(viewer.level(), Math.min(viewer.getBlockY(), pos.getY()) >> 4);
                boolean isDouble = state.getBlock() instanceof ChestBlock && state.getValue(ChestBlock.TYPE) != ChestType.SINGLE;
                if (!underground && column.skyVisible.get(packed) == state && !isDouble) {
                    exposed.add(packed);
                    usedSky = true;
                    continue;
                }
                if (underground && viewer.decoyView.hidesBox(viewer, pos)) {
                    usedDecoy = viewer.decoyView.currentGeometry(viewer);
                    continue;
                }
                boolean sealed = true;
                for (var face : FACES) {
                    var adjacent = viewer.level().getBlockStateIfLoaded(pos.relative(face));
                    if (adjacent != null && !adjacent.isSolidRender()) {
                        sealed = false;
                        break;
                    }
                }
                if (sealed) continue;
                var box = state.getShape(viewer.level(), pos).bounds().deflate(0.002).move(pos);
                boolean visible = !underground && column.skyVisible.get(packed) == state;
                if (!visible && !underground && openSky(viewer, pos, box, column.skyEyes, column)) {
                    column.skyVisible.put(packed, state);
                    visible = true;
                }
                if (visible) {
                    exposed.add(packed);
                    usedSky = true;
                } else {
                    if (!underground && viewer.decoyView.hidesBox(viewer, pos)) {
                        usedDecoy = viewer.decoyView.currentGeometry(viewer);
                        continue;
                    }
                    allProven = false;
                    visible = trace(viewer, pos, box.getCenter(), eye, center, underground, exposed);
                }
                for (int i = 0; i < 8 && (!visible || underground); ++i) {
                    Vec3 corner = new Vec3((i & 1) == 0 ? box.minX : box.maxX, (i & 2) == 0 ? box.minY : box.maxY,
                        (i & 4) == 0 ? box.minZ : box.maxZ);
                    visible |= trace(viewer, pos, corner, eye, center, underground, exposed);
                }
                if (visible && isDouble) {
                    allProven = false;
                    var direction = ChestBlock.getConnectedDirection(state);
                    var mate = pos.relative(direction);
                    var other = viewer.level().getBlockStateIfLoaded(mate);
                    if (other != null && other.is(state.getBlock()) && other.getValue(ChestBlock.TYPE) != ChestType.SINGLE
                            && ChestBlock.getConnectedDirection(other) == direction.getOpposite()) exposed.add(mate.asLong());
                }
            }
        }
        column.eye = eye;
        column.lastScanTick = viewer.tickCount;
        column.hasSky = usedSky;
        column.decoyGeometry = usedDecoy;
        if (found && allProven) {
            AABB region = null;
            if (usedSky) region = column.skyEyes;
            if (usedDecoy != null) region = region == null ? usedDecoy.holdCell() : region.intersect(usedDecoy.holdCell());
            column.validEyes = region != null ? region : column.skyEyes;
        } else {
            column.validEyes = null;
        }
        column.revision = revision;
        if (!exposed.equals(column.exposed)) {
            scratch = column.exposed;
            column.exposed = exposed;
            changed = true;
        }
        return found;
    }

    /** A ray from the lid to any eye in the cell exits above the chest and stays above the real terrain. */
    private static boolean openSky(ServerPlayer viewer, BlockPos pos, AABB box, AABB eyes, Column column) {
        if (eyes.minY <= pos.getY() + 1) return false;
        double x = (eyes.minX + eyes.maxX) * 0.5 > pos.getX() + .5 ? box.minX : box.maxX;
        double z = (eyes.minZ + eyes.maxZ) * 0.5 > pos.getZ() + .5 ? box.minZ : box.maxZ;
        double t = (pos.getY() + 1 - box.maxY) / (eyes.minY - box.maxY);
        if (x + (eyes.minX - x) * t <= pos.getX() || x + (eyes.maxX - x) * t >= pos.getX() + 1
                || z + (eyes.minZ - z) * t <= pos.getZ() || z + (eyes.maxZ - z) * t >= pos.getZ() + 1) return false;
        int x0 = Math.min(pos.getX(), net.minecraft.util.Mth.floor(eyes.minX)) >> 4;
        int z0 = Math.min(pos.getZ(), net.minecraft.util.Mth.floor(eyes.minZ)) >> 4;
        int x1 = Math.max(pos.getX(), net.minecraft.util.Mth.floor(eyes.maxX)) >> 4;
        int z1 = Math.max(pos.getZ(), net.minecraft.util.Mth.floor(eyes.maxZ)) >> 4;
        if ((long)(x1 - x0 + 1) * (z1 - z0 + 1) > 64) return false;
        for (int cx = x0; cx <= x1; cx++) for (int cz = z0; cz <= z1; cz++) {
            var chunk = viewer.level().getChunkSource().getChunkAtIfLoadedImmediately(cx, cz);
            if (chunk == null) return false;
            int top = chunk.fogSkyTop();
            if (top <= pos.getY()) continue;
            // Before reaching a more distant chunk, every ray has already climbed this far.
            double dx = Math.max(0, Math.max(cx * 16.0 - x, x - (cx + 1) * 16.0));
            double dz = Math.max(0, Math.max(cz * 16.0 - z, z - (cz + 1) * 16.0));
            double fraction = Math.max(dx / Math.max(1, Math.max(x - eyes.minX, eyes.maxX - x)),
                    dz / Math.max(1, Math.max(z - eyes.minZ, eyes.maxZ - z)));
            if (box.maxY + fraction * (eyes.minY - box.maxY) <= top + 1.00001) return false;
        }
        // Only register watches once the open-sky proof actually succeeds, deduplicated per skyEyes epoch.
        for (int cx = x0; cx <= x1; cx++) for (int cz = z0; cz <= z1; cz++) {
            long ckey = ChunkPos.pack(cx, cz);
            if (column.watchedSkyChunks.add(ckey)) {
                var chunk = viewer.level().getChunkSource().getChunkAtIfLoadedImmediately(cx, cz);
                if (chunk != null) chunk.watchFogSky(column);
            }
        }
        return true;
    }

    private boolean trace(ServerPlayer viewer, BlockPos target, Vec3 start, Vec3 eye, SectionPos center,
                          boolean underground, LongOpenHashSet exposed) {
        var path = underground ? pathScratch : null;
        if (path != null) path.clear();
        var level = viewer.level();
        var decoy = viewer.decoyView;
        var cur = cursorScratch;
        cur.reset();
        // A ray usually crosses many blocks in the same section. Never cause a chunk load.
        boolean clear = BlockGetter.traverseBlocks(start, eye, cur, (cursor, pos) -> {
            if (pos.equals(target)) return null;
            int x = pos.getX() >> 4, y = pos.getY() >> 4, z = pos.getZ() >> 4;
            if (x != cursor.x || y != cursor.y || z != cursor.z) {
                var chunk = level.getChunkSource().getChunkAtIfLoadedImmediately(x, z);
                if (chunk == null) return false;
                cursor.x = x;
                cursor.y = y;
                cursor.z = z;
                cursor.section = level.isOutsideBuildHeight(pos.getY()) ? null : chunk.getSection(chunk.getSectionIndexFromSectionY(y));
                cursor.synthetic = underground && decoy.sentMain(x, z).synthetic(y);
            }
            if (!underground && (cursor.section == null || cursor.section.hasOnlyAir())) return null;
            var state = cursor.section == null ? Blocks.VOID_AIR.defaultBlockState()
                : cursor.section.getBlockState(pos.getX() & 15, pos.getY() & 15, pos.getZ() & 15);
            if (state.isSolidRender()) return false;
            // Glass panes have a collision shape, even though a player sees through them.
            if (!state.isAir() && !state.is(Blocks.GLASS_PANE) && !(state.getBlock() instanceof StainedGlassPaneBlock)
                    && !(state.getBlock() instanceof LeavesBlock)
                    && state.getVisualShape(level, pos, CollisionContext.empty()).clip(start, eye, pos) != null) return false;
            if (cursor.synthetic && path != null && StorageFog.deep(level, pos.getY() >> 4)
                    && !StorageFog.near(center, pos.getX() >> 4, pos.getY() >> 4, pos.getZ() >> 4)
                    && !StorageFog.mask(state)) path.add(pos.asLong());
            return null;
        }, cursor -> true);
        if (clear) {
            exposed.add(target.asLong());
            if (path != null && !path.isEmpty()) {
                for (int i = 0, size = path.size(); i < size; i++) exposed.add(path.getLong(i));
            }
        }
        return clear;
    }

    private void publish() {
        if (!changed) return;
        Map<Long, BitSet> next = new HashMap<>();
        for (var column : columns.values()) {
            column.exposed.forEach((long packed) -> {
                var pos = BlockPos.of(packed);
                next.computeIfAbsent(SectionPos.asLong(pos), ignored -> new BitSet()).set(index(pos));
            });
        }
        var previous = cells;
        previous.forEach((section, bits) -> {
            if (!bits.equals(next.get(section))) refresh.add(ChunkPos.pack(SectionPos.x(section), SectionPos.z(section)));
        });
        next.forEach((section, bits) -> {
            if (!previous.containsKey(section)) refresh.add(ChunkPos.pack(SectionPos.x(section), SectionPos.z(section)));
        });
        cells = next;
        changed = false;
    }
}
