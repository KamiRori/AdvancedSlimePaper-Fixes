package com.infernalsuite.asp.level;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectMaps;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.core.Direction.Axis;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/** Packet terrain may be fictional only when a real opaque barrier covers the entire view of it. */
public final class DecoyView {
    public static final Column REAL = new Column(0, new byte[0]);
    private static final byte ROCK = 1, DECORATED = 2;
    private static final int BUFFER = 32;
    private static final Axis[] AXES = {Axis.X, Axis.Y, Axis.Z};

    public static final class Column {
        private final int bottom;
        private final byte[] modes;

        private Column(int bottom, byte[] modes) {
            this.bottom = bottom;
            this.modes = modes;
        }

        private byte mode(int sy) {
            int i = sy - bottom;
            return i >= 0 && i < modes.length ? modes[i] : 0;
        }

        public boolean synthetic(int sy) { return mode(sy) != 0; }
        public boolean decorated(int sy) { return mode(sy) == DECORATED; }

        private boolean same(Column other) {
            return bottom == other.bottom && Arrays.equals(modes, other.modes);
        }

        private boolean needsWithdrawal(Column next) {
            for (int i = 0; i < modes.length; i++) {
                if (modes[i] > next.mode(bottom + i)) return true;
            }
            return false;
        }
    }

    private final Map<Long, Column> sent = new ConcurrentHashMap<>();
    private final Long2ObjectOpenHashMap<Column> mainSent = new Long2ObjectOpenHashMap<>();
    private final LongArrayList withdrawals = new LongArrayList();
    private Evaluation evaluation;
    private boolean refresh;
    private final LongLinkedOpenHashSet promotions = new LongLinkedOpenHashSet();

    public Column sent(int x, int z) {
        return sent.getOrDefault(ChunkPos.pack(x, z), REAL);
    }

    Column sentMain(int x, int z) {
        return mainSent.getOrDefault(ChunkPos.pack(x, z), REAL);
    }

    /** A near boundary crossing cannot affect this section's decoy blocks, light or tiles
     * when both projections are real. Leave pending changes elsewhere in the column alone. */
    boolean unchangedRealSection(ServerPlayer viewer, int x, int sy, int z) {
        if (!viewer.level().getServer().isSameThread() || !BomisuMsptGovernor.isDecoysAllowed()) return false;
        var previous = sent.get(ChunkPos.pack(x, z));
        if (previous == null || previous.synthetic(sy)) return false;
        updateEye(viewer);
        Column next = evaluation.column(x, z);
        return previous == next || previous.same(next);
    }

    Geometry currentGeometry(ServerPlayer viewer) {
        updateEye(viewer);
        return evaluation.geometry;
    }

    boolean hidesChest(ServerPlayer viewer, net.minecraft.core.BlockPos pos) {
        if (!StorageFog.deep(viewer.level(), pos.getY() >> 4)) return false;
        updateEye(viewer);
        return evaluation.geometry.hiddenTile(pos.getX() >> 4, pos.getY() >> 4, pos.getZ() >> 4);
    }

    boolean hidesBox(ServerPlayer viewer, net.minecraft.core.BlockPos pos) {
        updateEye(viewer);
        return evaluation.geometry.hidesBox(pos);
    }

    public void clear() {
        sent.clear();
        mainSent.clear();
        promotions.clear();
        withdrawals.clear();
        evaluation = null;
        refresh = false;
    }

    void forget(long key) {
        sent.remove(key);
        mainSent.remove(key);
        if (evaluation != null) evaluation.columns.remove(key);
        promotions.remove(key);
    }

    public Column prepare(ServerPlayer viewer, LevelChunk chunk) {
        if (!StorageFog.isOverworldLike(viewer.level()) || !BomisuMsptGovernor.isDecoysAllowed()) return REAL;
        int x = chunk.getPos().x(), z = chunk.getPos().z();
        long key = chunk.getPos().pack();
        if (!viewer.level().getServer().isSameThread()) {
            // An asynchronous refresh cannot prove visibility against live terrain.
            sent.put(key, REAL);
            return REAL;
        }
        updateEye(viewer);
        Column column = evaluation.column(x, z);
        sent.put(key, column);
        mainSent.put(key, column);
        return column;
    }

    private void updateEye(ServerPlayer viewer) {
        Vec3 eye = viewer.getEyePosition();
        if (evaluation == null || evaluation.level != viewer.level() || !evaluation.geometry.valid || !evaluation.geometry.holdCell.contains(eye)) {
            if (evaluation != null && evaluation.level != viewer.level()) {
                sent.clear();
                mainSent.clear();
                promotions.clear();
                withdrawals.clear();
            }
            evaluation = new Evaluation(viewer, viewer.level().getChunkSource().fogGeometry.get(viewer, eye));
            refresh = true;
        }
    }

    void tick(ServerPlayer viewer) {
        prepareTick(viewer);
        computeTick(viewer);
        finishTick(viewer);
    }

    void prepareTick(ServerPlayer viewer) {
        if (evaluation != null && evaluation.level != viewer.level()) {
            clear();
        }
        if (!StorageFog.isOverworldLike(viewer.level()) || !BomisuMsptGovernor.isDecoysAllowed()) return;
        updateEye(viewer);
        if (mainSent.isEmpty()) return;
        // Opening a wall invalidates its proof immediately, even for a stationary viewer.
        // Retry failed proofs less frequently (e.g. after a wall closes or chunks finish loading).
        if (((viewer.tickCount + viewer.getId()) & 63) == 0) {
            evaluation.geometry.retryMisses(viewer.level().getGameTime());
        }
        if (evaluation.generation != evaluation.geometry.generation) {
            evaluation.generation = evaluation.geometry.generation;
            evaluation.layouts.clear();
            evaluation.columns.clear();
            refresh = true;
        }
    }

    /** Safe to execute in a world-frozen parallel barrier; touches only this viewer's DecoyView and synchronized Geometry cache. */
    void computeTick(ServerPlayer viewer) {
        if (!StorageFog.isOverworldLike(viewer.level()) || !BomisuMsptGovernor.isDecoysAllowed() || mainSent.isEmpty() || !refresh) return;
        var loader = viewer.moonrise$getChunkLoader();
        if (loader == null) return;
        refresh = false;
        withdrawals.clear();
        var sentRaw = loader.getSentChunksRaw();
        var it = Long2ObjectMaps.fastIterator(mainSent);
        while (it.hasNext()) {
            var entry = it.next();
            long key = entry.getLongKey();
            if (!sentRaw.contains(key)) {
                it.remove();
                sent.remove(key);
                continue;
            }
            int x = ChunkPos.getX(key), z = ChunkPos.getZ(key);
            var previous = entry.getValue();
            var next = evaluation.column(x, z);
            if (previous.same(next)) continue;
            if (previous.needsWithdrawal(next)) {
                withdrawals.add(key);
            } else {
                promotions.add(key);
            }
        }
    }

    void finishTick(ServerPlayer viewer) {
        if (!StorageFog.isOverworldLike(viewer.level()) || !BomisuMsptGovernor.isDecoysAllowed()) return;
        var loader = viewer.moonrise$getChunkLoader();
        if (loader == null) return;
        if (!withdrawals.isEmpty()) {
            for (int i = 0, size = withdrawals.size(); i < size; i++) {
                long key = withdrawals.getLong(i);
                resend(viewer, ChunkPos.getX(key), ChunkPos.getZ(key));
            }
            withdrawals.clear();
        }
        // Pause optional decoy additions as soon as MSPT governor enters Level 1 (NO_RAYTRACE)
        if (!BomisuMsptGovernor.isDecoyPromotionsAllowed()) return;
        // Previously sent real terrain is safe. Pace only optional additions; never defer a withdrawal.
        int players = viewer.level().players().size();
        int interval = Math.max(1, (players + 3) / 4);
        if (promotions.isEmpty() || Math.floorMod(viewer.tickCount + viewer.getId(), interval) != 0) return;
        int budget = Math.max(1, 16 / Math.max(1, players));
        while (budget-- > 0 && !promotions.isEmpty()) {
            long key = promotions.removeFirstLong();
            if (!loader.getSentChunksRaw().contains(key)) continue;
            int x = ChunkPos.getX(key), z = ChunkPos.getZ(key);
            if (!sentMain(x, z).same(evaluation.column(x, z))) resend(viewer, x, z);
        }
    }

    private static void resend(ServerPlayer viewer, int x, int z) {
        var chunk = viewer.level().getChunkSource().getChunkAtIfLoadedImmediately(x, z);
        if (chunk != null) viewer.connection.send(StorageFog.packet(viewer, chunk));
    }

    private record Layout(DecoyTerrain.Placement placement, boolean fullyOccluded) {}

    private static final class Evaluation {
        final ServerLevel level;
        final long salt;
        final Geometry geometry;
        long generation;
        final Long2ObjectOpenHashMap<Layout> layouts = new Long2ObjectOpenHashMap<>();
        final Long2ObjectOpenHashMap<Column> columns = new Long2ObjectOpenHashMap<>();

        Evaluation(ServerPlayer viewer, Geometry geometry) {
            level = viewer.level();
            salt = StorageFog.salt(viewer);
            this.geometry = geometry;
            generation = geometry.generation;
        }

        Column column(int cx, int cz) {
            long key = ChunkPos.pack(cx, cz);
            Column result = columns.get(key);
            if (result == null) {
                result = evaluateColumn(cx, cz);
                columns.put(key, result);
            }
            return result;
        }

        private Column evaluateColumn(int cx, int cz) {
            int bottom = level.getMinSectionY();
            int top = Math.min(level.getMaxSectionY() + 1, Math.floorDiv(StorageFog.effectiveSeaLevel(level) - 8, 16));
            if (top <= bottom) return REAL;
            var modes = new byte[top - bottom];
            int cellX = Math.floorDiv(cx, DecoyTerrain.CELL), cellZ = Math.floorDiv(cz, DecoyTerrain.CELL);
            long cellKey = ChunkPos.pack(cellX, cellZ);
            Layout layout = layouts.get(cellKey);
            if (layout == null) {
                var p = DecoyTerrain.placement(level, salt, cellX, cellZ);
                layout = new Layout(p, p != null && fullyOccluded(p));
                layouts.put(cellKey, layout);
            }
            boolean synthetic = false;
            for (int sy = bottom; sy < top; sy++) {
                if (!geometry.hiddenTile(cx, sy, cz)) continue;
                synthetic = true;
                boolean suppressStructure = layout.placement != null && !layout.fullyOccluded && layout.placement.at(cx, sy, cz) != null;
                modes[sy - bottom] = suppressStructure ? ROCK : DECORATED;
            }
            return synthetic ? new Column(bottom, modes) : REAL;
        }

        private boolean fullyOccluded(DecoyTerrain.Placement p) {
            AABB bounds = p.bounds();
            if (geometry.eyes.distanceToSqr(bounds) <= BUFFER * BUFFER) return false;
            for (int x = p.cx(); x < ((int) bounds.maxX >> 4); x++) {
                for (int y = p.sy(); y < ((int) bounds.maxY >> 4); y++) {
                    for (int z = p.cz(); z < ((int) bounds.maxZ >> 4); z++) {
                        if (p.at(x, y, z) != null && !geometry.hiddenTile(x, y, z)) return false;
                    }
                }
            }
            return true;
        }

    }

    /** A proof covers every camera in the cell. Layouts and packets stay per player. */
    public static final class Cache {
        private final LinkedHashMap<Long, Geometry> cells = new LinkedHashMap<>(64, .75f, true);
        private long blocksAdded;
        private long chunksLoaded;

        public void coverAdded() {
            blocksAdded++;
        }

        public void blockCoverAdded() {
            blocksAdded++;
        }

        public void chunkLoaded() {
            chunksLoaded++;
        }

        public synchronized void clear() {
            for (Geometry g : cells.values()) g.invalidate();
            cells.clear();
        }

        private synchronized Geometry get(ServerPlayer viewer, Vec3 eye) {
            ServerLevel level = viewer.level();
            int high = (StorageFog.effectiveSeaLevel(level) + 47) & ~15;
            int width = eye.y >= high ? 64 : 8, height = eye.y >= high ? 16 : 8;
            int x = Mth.floor(eye.x) & -width, y = Mth.floor(eye.y) & -height, z = Mth.floor(eye.z) & -width;
            long key = SectionPos.asLong(x >> 3, y >> 3, z >> 3);
            Geometry geometry = cells.get(key);
            if (geometry == null || !geometry.valid || !geometry.eyeCell.contains(eye)) {
                geometry = new Geometry(level, new AABB(x, y, z, x + width, y + height, z + width));
                cells.put(key, geometry);
                if (cells.size() > 512) cells.pollFirstEntry();
            }
            return geometry;
        }
    }

    public static final class Geometry {
        public final java.lang.ref.WeakReference<Geometry> selfRef = new java.lang.ref.WeakReference<>(this);
        final ServerLevel level;
        final AABB eyeCell, holdCell, eyes;
        final it.unimi.dsi.fastutil.longs.Long2ByteOpenHashMap tiles = new it.unimi.dsi.fastutil.longs.Long2ByteOpenHashMap();
        final it.unimi.dsi.fastutil.longs.Long2ByteOpenHashMap chestBoxes = new it.unimi.dsi.fastutil.longs.Long2ByteOpenHashMap();
        final ArrayList<LevelChunkSection> trial = new ArrayList<>();
        private volatile boolean valid = true;
        private boolean sawUnloadedChunk;
        private long lastRetry, lastBlocksAdded, lastChunksLoaded, generation;

        private Geometry(ServerLevel level, AABB eyeCell) {
            this.level = level;
            this.eyeCell = eyeCell;
            // All occlusion proofs use `eyes = eyeCell.inflate(4)`, so holding the active cell
            // within `eyeCell.inflate(2)` stays strictly inside the proven volume and avoids jump-boundary churn.
            this.holdCell = eyeCell.inflate(2.0);
            eyes = eyeCell.inflate(4);
            lastRetry = level.getGameTime();
            var cache = level.getChunkSource().fogGeometry;
            lastBlocksAdded = cache.blocksAdded;
            lastChunksLoaded = cache.chunksLoaded;
        }

        public void invalidate() {
            valid = false;
        }

        public boolean isValid() {
            return valid;
        }

        public AABB eyeCell() {
            return eyeCell;
        }

        public AABB holdCell() {
            return holdCell;
        }

        synchronized boolean hidesBox(net.minecraft.core.BlockPos pos) {
            long key = pos.asLong();
            byte cached = chestBoxes.get(key);
            if (cached == 0) {
                AABB target = new AABB(pos);
                boolean hidden = quickScreen(target, 1) || quickScreen(target, 0) || quickScreen(target, 2);
                cached = (byte) (hidden ? 2 : 1);
                chestBoxes.put(key, cached);
            }
            return cached == 2;
        }

        void retryMisses(long tick) {
            var cache = level.getChunkSource().fogGeometry;
            long blocks = cache.blocksAdded;
            long chunks = cache.chunksLoaded;
            long elapsed = tick - lastRetry;
            if (elapsed >= 0 && elapsed < 64) return;
            boolean retryAll = blocks != lastBlocksAdded || elapsed >= 512 || elapsed < 0;
            boolean retryIncomplete = chunks != lastChunksLoaded;
            if (!retryAll && !retryIncomplete) return;
            lastBlocksAdded = blocks;
            lastChunksLoaded = chunks;
            lastRetry = tick;
            boolean removed = retryAll
                ? tiles.values().removeIf((int value) -> value == 1 || value == 3)
                : tiles.values().removeIf((int value) -> value == 3);
            if (retryAll) chestBoxes.values().removeIf((int value) -> value == 1);
            if (removed) generation++;
        }

        private synchronized boolean hiddenTile(int cx, int sy, int cz) {
            // Share one proof between eight sections, including beyond a chunk boundary.
            int x = cx >> 1, y = sy >> 1, z = cz >> 1;
            long key = SectionPos.asLong(x, y, z);
            byte cached = tiles.get(key);
            if (cached == 0) {
                AABB target = new AABB(x * 32, y * 32, z * 32, x * 32 + 32, y * 32 + 32, z * 32 + 32);
                sawUnloadedChunk = false;
                boolean hidden = eyes.distanceToSqr(target) > BUFFER * BUFFER
                    && (screen(target, 1) || screen(target, 0) || screen(target, 2));
                cached = (byte)(hidden ? 2 : (sawUnloadedChunk ? 3 : 1));
                tiles.put(key, cached);
            }
            return cached == 2;
        }

        private static final int[] NEAR_TILE_OFFSETS = {1, 9};
        private static final int[] NEAR_BOX_OFFSETS = {0, 2, 6, 14, 26, 40};

        private boolean quickScreen(AABB target, int axis) {
            Axis n = AXES[axis], u = AXES[(axis + 1) % 3], v = AXES[(axis + 2) % 3];
            int sign = target.min(n) >= eyes.max(n) ? 1 : -1;
            double eyeNear = sign > 0 ? eyes.max(n) : -eyes.min(n), eyeFar = sign > 0 ? eyes.min(n) : -eyes.max(n);
            double targetNear = sign > 0 ? target.min(n) : -target.max(n), targetFar = sign > 0 ? target.max(n) : -target.min(n);
            if (eyeNear + 0.5 >= targetNear) return false;
            for (int back : NEAR_BOX_OFFSETS) {
                double plane = targetNear - back - 0.5;
                if (plane <= eyeNear + 0.5) break;
                if (testPlane(axis, u, v, sign, eyeNear, eyeFar, targetNear, targetFar, target, plane)) return true;
            }
            return false;
        }

        private boolean screen(AABB target, int axis) {
            Axis n = AXES[axis], u = AXES[(axis + 1) % 3], v = AXES[(axis + 2) % 3];
            int sign = target.min(n) >= eyes.max(n) ? 1 : -1;
            double eyeNear = sign > 0 ? eyes.max(n) : -eyes.min(n), eyeFar = sign > 0 ? eyes.min(n) : -eyes.max(n);
            double targetNear = sign > 0 ? target.min(n) : -target.max(n), targetFar = sign > 0 ? target.max(n) : -target.min(n);
            if (eyeNear + 0.5 >= targetNear) return false;
            // Intersect the whole eye-box -> target-box cone with a plane midway through a block layer.
            // When the eye box is larger than the target, check 2 planes right outside the target first.
            if (eyes.getSize() > target.getSize()) {
                for (int back : NEAR_TILE_OFFSETS) {
                    double plane = targetNear - back - 0.5;
                    if (plane <= eyeNear + 0.5) break;
                    if (testPlane(axis, u, v, sign, eyeNear, eyeFar, targetNear, targetFar, target, plane)) return true;
                }
            }
            for (int step = 0; step <= 192 && eyeNear + step + 0.5 < targetNear; step += step < 8 ? 2 : 8) {
                double plane = eyeNear + step + 0.5;
                if (testPlane(axis, u, v, sign, eyeNear, eyeFar, targetNear, targetFar, target, plane)) return true;
            }
            return false;
        }

        private boolean testPlane(int axis, Axis u, Axis v, int sign, double eyeNear, double eyeFar,
                                  double targetNear, double targetFar, AABB target, double plane) {
            double t0 = (plane - eyeNear) / (targetFar - eyeNear);
            double t1 = (plane - eyeFar) / (targetNear - eyeFar);
            int u0 = lower(eyes.min(u), target.min(u), t0, t1), u1 = upper(eyes.max(u), target.max(u), t0, t1);
            int v0 = lower(eyes.min(v), target.min(v), t0, t1), v1 = upper(eyes.max(v), target.max(v), t0, t1);
            // Grazing angles and columns awaiting unload after a teleport can span enormous rectangles.
            if (u1 - u0 >= 96 || v1 - v0 >= 96) return false;
            trial.clear();
            try {
                if (opaque(axis, Mth.floor(sign * plane), u0, u1, v0, v1)) {
                    for (LevelChunkSection section : trial) section.watchFogGeometry(this);
                    return true;
                }
                return false;
            } finally {
                trial.clear();
            }
        }

        private static int lower(double eye, double target, double t0, double t1) {
            return Mth.floor(Mth.lerp(target >= eye ? t0 : t1, eye, target) - 0.00001);
        }

        private static int upper(double eye, double target, double t0, double t1) {
            return Mth.floor(Mth.lerp(target >= eye ? t1 : t0, eye, target) + 0.00001);
        }

        private boolean opaque(int axis, int normal, int u0, int u1, int v0, int v1) {
            for (int v = v0; v <= v1; v = (v | 15) + 1) {
                for (int u = u0; u <= u1; u = (u | 15) + 1) {
                    int x = axis == 0 ? normal : axis == 1 ? v : u;
                    int y = axis == 0 ? u : axis == 1 ? normal : v;
                    int z = axis == 0 ? v : axis == 1 ? u : normal;
                    if (level.isOutsideBuildHeight(y)) return false;
                    var chunk = level.getChunkSource().getChunkAtIfLoadedImmediately(x >> 4, z >> 4);
                    if (chunk == null) {
                        sawUnloadedChunk = true;
                        return false;
                    }
                    var section = chunk.getSection(chunk.getSectionIndex(y));
                    if (!section.fogOpaqueRectangle(axis, normal & 15, u & 15, Math.min(u1, u | 15) & 15,
                            v & 15, Math.min(v1, v | 15) & 15)) return false;
                    trial.add(section);
                }
            }
            return true;
        }
    }
}
