package com.infernalsuite.asp.level;

import it.unimi.dsi.fastutil.shorts.Short2ObjectOpenHashMap;
import java.util.BitSet;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.*;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.entity.BlockEntityTypes;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;

/** Packet-only terrain. The world, block entities and inventory contents are never edited. */
public final class StorageFog {
    public static final boolean ENABLED = Boolean.parseBoolean(System.getProperty("bomisu.blockEsp", "true"));
    private static final long SALT = ThreadLocalRandom.current().nextLong();
    // Hysteresis prevents jumping on section boundaries (e.g. Y=63<->64) or PvP strafing across chunk borders
    // from spamming full chunk reloads. near() still retains >=12 blocks vertically and >=14 blocks horizontally.
    private static final int HYSTERESIS_Y = 4;
    private static final int HYSTERESIS_XZ = 2;

    private StorageFog() {}

    public static boolean near(SectionPos center, int x, int y, int z) {
        return Math.abs(center.x()-x) <= 1 && Math.abs(center.y()-y) <= 1 && Math.abs(center.z()-z) <= 1;
    }

    public static boolean isOverworldLike(Level level) {
        if (level.dimension() == Level.OVERWORLD) return true;
        if (level instanceof net.minecraft.server.level.ServerLevel sl) {
            return sl.getTypeKey() == net.minecraft.world.level.dimension.LevelStem.OVERWORLD;
        }
        return level.dimension() != Level.NETHER && level.dimension() != Level.END;
    }

    public static int effectiveSeaLevel(Level level) {
        int configured = BomisuAntiEspConfig.decoySeaLevel();
        if (configured != Integer.MIN_VALUE) return configured;
        int sea = level.getSeaLevel();
        // ASP SlimeWorld (FlatLevelSource) defaults seaLevel to -63, which would disable underground decoys.
        if (sea <= level.getMinY() + 16 && isOverworldLike(level)) return 63;
        return sea;
    }

    public static boolean deep(Level level, int sectionY) {
        return isOverworldLike(level) && (sectionY + 1) * 16 <= effectiveSeaLevel(level) - 8;
    }

    public static boolean mask(BlockState state) {
        return BomisuAntiEspConfig.isMasked(state);
    }

    private static BlockState filler(Level level, int sy) {
        if (level instanceof net.minecraft.server.level.ServerLevel sl) {
            var stem = sl.getTypeKey();
            if (stem == net.minecraft.world.level.dimension.LevelStem.NETHER) return Blocks.NETHERRACK.defaultBlockState();
            if (stem == net.minecraft.world.level.dimension.LevelStem.END) return Blocks.END_STONE.defaultBlockState();
            return (sy < 0 ? Blocks.DEEPSLATE : Blocks.STONE).defaultBlockState();
        }
        if (level.dimension() == Level.NETHER) return Blocks.NETHERRACK.defaultBlockState();
        if (level.dimension() == Level.END) return Blocks.END_STONE.defaultBlockState();
        return (sy < 0 ? Blocks.DEEPSLATE : Blocks.STONE).defaultBlockState();
    }

    public static long salt(ServerPlayer player) {
        var id = player.getUUID();
        return SALT ^ id.getMostSignificantBits() ^ id.getLeastSignificantBits() ^ player.level().getSeed();
    }

    public static LevelChunkSection project(LevelChunk chunk, int index, SectionPos center, long salt, Map<Long, BitSet> sight, DecoyView.Column view) {
        LevelChunkSection real = chunk.getSection(index);
        if (!BomisuMsptGovernor.isMaskingAllowed()) return real;
        int sy = chunk.getMinSectionY() + index;
        int x = chunk.getPos().x(), z = chunk.getPos().z();
        if (near(center, x, sy, z)) return real;
        Level level = chunk.getLevel();
        BitSet visible = BomisuMsptGovernor.isRaytraceAllowed() ? sight.get(SectionPos.asLong(x, sy, z)) : null;
        if (view.synthetic(sy) && BomisuMsptGovernor.isDecoysAllowed()) {
            var slice = view.decorated(sy) ? DecoyTerrain.slice(level, salt, x, sy, z) : DecoyTerrain.ROCK;
            var decoy = slice.section(level, sy);
            if (visible == null) return decoy;
            var states = decoy.getStates().copy();
            for (int i = visible.nextSetBit(0); i >= 0; i = visible.nextSetBit(i + 1)) {
                int lx = i & 15, ly = i >> 8, lz = (i >> 4) & 15;
                var state = real.getBlockState(lx, ly, lz);
                if (ChestSight.exposable(state)) states.getAndSetUnchecked(lx, ly, lz, state);
            }
            return new LevelChunkSection(states, decoy.getBiomes().copy());
        }
        boolean cacheable = level.getServer().isSameThread();
        if (cacheable) {
            var positions = real.fogStoragePositions();
            if (positions.length == 0) return real;
            if (real.fogMaskedSection == null) real.fogMaskedSection = maskSection(chunk, real, sy, null);
            if (visible == null) return real.fogMaskedSection;
            var masked = real.fogMaskedSection;
            net.minecraft.world.level.chunk.PalettedContainer<BlockState> shown = null;
            for (int i : positions) {
                int lx = i & 15, ly = i >> 8, lz = i >> 4 & 15;
                var state = real.getBlockState(lx, ly, lz);
                if (visible.get(i) && ChestSight.chest(state)) {
                    if (shown == null) shown = masked.getStates().copy();
                    shown.getAndSetUnchecked(lx, ly, lz, state);
                }
            }
            return shown == null ? masked : new LevelChunkSection(shown, real.getBiomes().copy());
        }
        if (!real.getStates().maybeHas(StorageFog::mask)) return real;
        return maskSection(chunk, real, sy, visible);
    }

    private static LevelChunkSection maskSection(LevelChunk chunk, LevelChunkSection real, int sy, BitSet visible) {
        var level = chunk.getLevel();
        var states = level.palettedContainerFactory().createForBlockStates(level, chunk.getPos(), sy);
        BlockState fill = filler(level, sy);
        for (int i = 0; i < 4096; ++i) {
            int lx = i & 15, ly = i >> 8, lz = i >> 4 & 15;
            BlockState state = real.getBlockState(lx, ly, lz);
            boolean showChest = visible != null && visible.get(i) && ChestSight.chest(state);
            states.getAndSetUnchecked(lx, ly, lz, !showChest && mask(state) ? fill : state);
        }
        return new LevelChunkSection(states, real.getBiomes().copy());
    }

    public static ClientboundLevelChunkWithLightPacket packet(ServerPlayer player, LevelChunk chunk) {
        var level = player.level();
        boolean async = com.infernalsuite.asp.async.BomisuThreading.useAsyncStorageFogResend()
                && com.infernalsuite.asp.async.BomisuThreading.useAsyncChunkSend(player, chunk.getPos().x(), chunk.getPos().z());
        return new ClientboundLevelChunkWithLightPacket(chunk, level.getLightEngine(), null, null,
                level.chunkPacketBlockController.shouldModify(player, chunk), player, async);
    }

    public static SectionPos center(ServerPlayer player) {
        return player.storageFogCenter != null ? player.storageFogCenter : SectionPos.of(player);
    }

    public static void tickLevel(net.minecraft.server.level.ServerLevel level) {
        if (!ENABLED || !com.infernalsuite.asp.async.BomisuThreading.PARALLEL_ANTI_ESP) return;
        if (!BomisuMsptGovernor.isMaskingAllowed()) return;
        boolean decoysAllowed = BomisuMsptGovernor.isDecoysAllowed();
        boolean raytraceAllowed = BomisuMsptGovernor.isRaytraceAllowed();
        if (!decoysAllowed && !raytraceAllowed) return;
        var players = level.players();
        int count = players.size();
        if (count == 0) return;
        ServerPlayer[] snapshot = players.toArray(new ServerPlayer[0]);
        for (int i = 0; i < snapshot.length; i++) {
            ServerPlayer p = snapshot[i];
            if (p.isRemoved() || p.connection == null) continue;
            if (p.storageFogCenter == null) p.storageFogCenter = SectionPos.of(p.blockPosition());
            if (decoysAllowed && p.decoyView != null) p.decoyView.prepareTick(p);
        }
        com.infernalsuite.asp.async.BomisuThreading.runParallel(snapshot.length, 4, (from, to) -> {
            for (int i = from; i < to; i++) {
                ServerPlayer p = snapshot[i];
                if (p.isRemoved() || p.connection == null) continue;
                if (decoysAllowed && p.decoyView != null) p.decoyView.computeTick(p);
                if (raytraceAllowed && p.chestSight != null) p.chestSight.computeTick(p);
            }
        });
        for (int i = 0; i < snapshot.length; i++) {
            ServerPlayer p = snapshot[i];
            if (p.isRemoved() || p.connection == null) continue;
            if (decoysAllowed && p.decoyView != null) p.decoyView.finishTick(p);
            if (raytraceAllowed && p.chestSight != null) p.chestSight.flushRefresh(p);
        }
    }

    private static boolean withinHysteresis(int blockCoord, int oldSection, int margin) {
        int min = (oldSection << 4) - margin;
        int max = (oldSection << 4) + 15 + margin;
        return blockCoord >= min && blockCoord <= max;
    }

    /** Synchronizes storageFogCenter immediately on same-world teleports before the teleport packet is sent. */
    public static void onTeleport(ServerPlayer player) {
        if (!ENABLED || player.storageFogCenter == null) return;
        move(player);
    }

    public static void move(ServerPlayer player) {
        SectionPos old = player.storageFogCenter;
        var pos = player.blockPosition();
        boolean parallel = com.infernalsuite.asp.async.BomisuThreading.PARALLEL_ANTI_ESP;
        int rawX = pos.getX() >> 4, rawY = pos.getY() >> 4, rawZ = pos.getZ() >> 4;
        int nextX = old != null && withinHysteresis(pos.getX(), old.x(), HYSTERESIS_XZ) ? old.x() : rawX;
        int nextY = old != null && withinHysteresis(pos.getY(), old.y(), HYSTERESIS_Y) ? old.y() : rawY;
        int nextZ = old != null && withinHysteresis(pos.getZ(), old.z(), HYSTERESIS_XZ) ? old.z() : rawZ;
        if (old != null && old.x() == nextX && old.y() == nextY && old.z() == nextZ) {
            if (!parallel) {
                player.decoyView.tick(player);
                player.chestSight.tick(player);
            }
            return;
        }
        SectionPos next = SectionPos.of(nextX, nextY, nextZ);
        player.storageFogCenter = next;
        player.chestSight.invalidate();
        if (!parallel) {
            player.decoyView.tick(player);
            player.chestSight.tick(player);
        }
        var loader = player.moonrise$getChunkLoader();
        if (old == null || loader == null) return;
        for (SectionPos anchor : new SectionPos[]{old, next}) {
            for (int x = anchor.x()-1; x <= anchor.x()+1; x++) for (int z = anchor.z()-1; z <= anchor.z()+1; z++) {
                boolean was = Math.abs(x-old.x()) <= 1 && Math.abs(z-old.z()) <= 1;
                boolean now = Math.abs(x-next.x()) <= 1 && Math.abs(z-next.z()) <= 1;
                if (was && now && (anchor == next || old.y() == next.y())) continue;
                if (!loader.getSentChunksRaw().contains(net.minecraft.world.level.ChunkPos.pack(x,z))) continue;
                LevelChunk chunk = player.level().getChunkSource().getChunkAtIfLoadedImmediately(x,z);
                if (chunk != null && changedView(player, chunk, old, next)) player.connection.send(packet(player, chunk));
            }
        }
    }

    private static boolean changedView(ServerPlayer player, LevelChunk chunk, SectionPos old, SectionPos next) {
        int x = chunk.getPos().x(), z = chunk.getPos().z();
        int minY = Math.max(chunk.getMinSectionY(), Math.min(old.y(), next.y()) - 1);
        int maxY = Math.min(chunk.getMaxSectionY(), Math.max(old.y(), next.y()) + 1);
        boolean checkSight = false;
        for (int y = minY; y <= maxY; y++) {
            if (near(old, x, y, z) == near(next, x, y, z)) continue;
            if (chunk.getSection(chunk.getSectionIndexFromSectionY(y)).fogStoragePositions().length > 0) return true;
            if (deep(chunk.getLevel(), y)) {
                if (old.y() <= next.y() || old.x() != next.x() || old.z() != next.z()
                        || !player.decoyView.unchangedRealSection(player, x, y, z)) return true;
                checkSight = true;
            }
        }
        return checkSight && player.chestSight.needsPacketRefresh(player, chunk);
    }

    private static boolean hidden(ServerPlayer player, BlockPos pos) {
        return !near(center(player), pos.getX() >> 4, pos.getY() >> 4, pos.getZ() >> 4);
    }

    public static Packet<?> filter(ServerPlayer player, Packet<?> packet) {
        var sight = player.chestSight;
        if (sight == null) return packet;
        boolean main = player.level().getServer().isSameThread();
        if (packet instanceof ClientboundForgetLevelChunkPacket p && main) {
            sight.forget(p.pos().pack());
            player.decoyView.forget(p.pos().pack());
        }
        if (!BomisuMsptGovernor.isMaskingAllowed()) return packet;
        if (packet instanceof ClientboundBundlePacket bundle) {
            java.util.List<Packet<? super ClientGamePacketListener>> kept = null;
            int index = 0;
            for (var entry : bundle.subPackets()) {
                var filtered = filter(player, entry);
                if (filtered != entry && kept == null) {
                    kept = new java.util.ArrayList<>();
                    var previous = bundle.subPackets().iterator();
                    for (int i = 0; i < index; i++) kept.add(previous.next());
                }
                if (kept != null && filtered != null) {
                    @SuppressWarnings("unchecked") var gamePacket = (Packet<? super ClientGamePacketListener>) filtered;
                    kept.add(gamePacket);
                }
                ++index;
            }
            return kept == null ? bundle : kept.isEmpty() ? null : new ClientboundBundlePacket(kept);
        }
        if (packet instanceof ClientboundLightUpdatePacket p && isOverworldLike(player.level()) && BomisuMsptGovernor.isDecoysAllowed()) {
            return new ClientboundLightUpdatePacket(p, player);
        }
        if (packet instanceof ClientboundBlockEntityDataPacket p && hidden(player, p.getPos())) {
            boolean storage = p.getType().validBlocks.stream().anyMatch(BomisuAntiEspConfig::isMaskedBlock);
            boolean visible = ChestSight.contains(sight.snapshot(), p.getPos())
                    && (!storage || p.getType().validBlocks.stream().anyMatch(BomisuAntiEspConfig::isRaytraced));
            if (!visible && (storage || synthetic(player, p.getPos()))) return null;
        }
        if (packet instanceof ClientboundBlockEventPacket p && hidden(player, p.getPos())
                && !ChestSight.allows(sight.snapshot(), p.getPos(), p.getBlock().defaultBlockState())
                && (synthetic(player, p.getPos()) || mask(p.getBlock().defaultBlockState()))) return null;
        if (packet instanceof ClientboundBlockUpdatePacket p) {
            if (main) {
                sight.invalidate();
                if (ChestSight.chest(p.getBlockState())) sight.track(net.minecraft.world.level.ChunkPos.containing(p.getPos()).pack());
            }
            if (!hidden(player, p.getPos()) || ChestSight.allows(sight.snapshot(), p.getPos(), p.getBlockState())) return packet;
            int sy = p.getPos().getY() >> 4;
            if (synthetic(player, p.getPos())) return null;
            if (mask(p.getBlockState())) return new ClientboundBlockUpdatePacket(p.getPos(), filler(player.level(), sy));
        }
        if (packet instanceof ClientboundSectionBlocksUpdatePacket p) {
            SectionPos s = p.fogSection();
            if (main) {
                sight.invalidate();
                p.runUpdates((pos, state) -> {
                    if (ChestSight.chest(state)) sight.track(s.chunk().pack());
                });
            }
            if (!near(center(player), s.x(), s.y(), s.z())) {
                boolean buried = player.decoyView.sent(s.x(), s.z()).synthetic(s.y());
                var visible = sight.snapshot();
                if (buried && !visible.containsKey(s.asLong())) return null;
                var states = new Short2ObjectOpenHashMap<BlockState>();
                p.runUpdates((pos, state) -> {
                    if (ChestSight.allows(visible, pos, state)) states.put(SectionPos.sectionRelativePos(pos), state);
                    else if (!buried) states.put(SectionPos.sectionRelativePos(pos), mask(state) ? filler(player.level(), s.y()) : state);
                });
                return states.isEmpty() ? null : new ClientboundSectionBlocksUpdatePacket(s, states);
            }
        }
        return packet;
    }

    private static boolean synthetic(ServerPlayer player, BlockPos pos) {
        return player.decoyView.sent(pos.getX() >> 4, pos.getZ() >> 4).synthetic(pos.getY() >> 4);
    }
}
