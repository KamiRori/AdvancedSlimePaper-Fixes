package com.infernalsuite.asp.level;

import it.unimi.dsi.fastutil.shorts.Short2ObjectOpenHashMap;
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
    private static final java.util.Set<Block> STORAGE = storageBlocks();

    private static java.util.Set<Block> storageBlocks() {
        var blocks = new java.util.HashSet<Block>();
        for (BlockEntityType<?> type : java.util.List.of(BlockEntityTypes.CHEST, BlockEntityTypes.TRAPPED_CHEST,
                BlockEntityTypes.ENDER_CHEST, BlockEntityTypes.BARREL, BlockEntityTypes.SHULKER_BOX,
                BlockEntityTypes.DISPENSER, BlockEntityTypes.DROPPER, BlockEntityTypes.HOPPER, BlockEntityTypes.FURNACE,
                BlockEntityTypes.BLAST_FURNACE, BlockEntityTypes.SMOKER, BlockEntityTypes.BREWING_STAND, BlockEntityTypes.CRAFTER,
                BlockEntityTypes.SHELF, BlockEntityTypes.CHISELED_BOOKSHELF, BlockEntityTypes.DECORATED_POT,
                BlockEntityTypes.CAMPFIRE, BlockEntityTypes.JUKEBOX, BlockEntityTypes.LECTERN, BlockEntityTypes.BEEHIVE,
                BlockEntityTypes.BRUSHABLE_BLOCK, BlockEntityTypes.VAULT, BlockEntityTypes.TRIAL_SPAWNER,
                BlockEntityTypes.PISTON, BlockEntityTypes.ENCHANTING_TABLE, BlockEntityTypes.BEACON)) blocks.addAll(type.validBlocks);
        return java.util.Set.copyOf(blocks);
    }

    private StorageFog() {}

    public static boolean near(SectionPos center, int x, int y, int z) {
        return Math.abs(center.x()-x) <= 1 && Math.abs(center.y()-y) <= 1 && Math.abs(center.z()-z) <= 1;
    }

    public static boolean deep(Level level, int sectionY) {
        return level.dimension() == Level.OVERWORLD && (sectionY + 1) * 16 <= level.getSeaLevel() - 8;
    }

    public static boolean mask(BlockState state) {
        // Includes non-Container holders such as lecterns, campfires, decorated pots and shelves.
        return STORAGE.contains(state.getBlock()) || state.is(Blocks.COMPOSTER) || state.is(Blocks.RESPAWN_ANCHOR)
                || state.is(Blocks.END_PORTAL_FRAME) || state.getBlock() instanceof net.minecraft.world.level.block.FlowerPotBlock
                || state.getBlock() instanceof net.minecraft.world.level.block.AbstractCauldronBlock;
    }

    private static BlockState filler(Level level, int sy) {
        if (level.dimension() == Level.NETHER) return Blocks.NETHERRACK.defaultBlockState();
        if (level.dimension() == Level.END) return Blocks.END_STONE.defaultBlockState();
        return (sy < 0 ? Blocks.DEEPSLATE : Blocks.STONE).defaultBlockState();
    }

    public static long salt(ServerPlayer player) {
        var id = player.getUUID();
        return SALT ^ id.getMostSignificantBits() ^ id.getLeastSignificantBits() ^ player.level().getSeed();
    }

    public static LevelChunkSection project(LevelChunk chunk, int index, SectionPos center, long salt) {
        LevelChunkSection real = chunk.getSection(index);
        int sy = chunk.getMinSectionY() + index;
        int x = chunk.getPos().x(), z = chunk.getPos().z();
        if (near(center, x, sy, z)) return real;
        Level level = chunk.getLevel();
        if (deep(level, sy)) {
            return DecoyTerrain.slice(level, salt, x, sy, z).section(level, sy);
        }
        if (!real.getStates().maybeHas(StorageFog::mask)) return real;
        var states = level.palettedContainerFactory().createForBlockStates(level, chunk.getPos(), sy);
        BlockState fill = filler(level, sy);
        for (int i = 0; i < 4096; ++i) {
            int lx = i & 15, ly = i >> 8, lz = i >> 4 & 15;
            BlockState state = real.getBlockState(lx, ly, lz);
            states.getAndSetUnchecked(lx, ly, lz, mask(state) ? fill : state);
        }
        return new LevelChunkSection(states, real.getBiomes().copy());
    }

    public static ClientboundLevelChunkWithLightPacket packet(ServerPlayer player, LevelChunk chunk) {
        var level = player.level();
        return new ClientboundLevelChunkWithLightPacket(chunk, level.getLightEngine(), null, null,
                level.chunkPacketBlockController.shouldModify(player, chunk), player);
    }

    public static SectionPos center(ServerPlayer player) {
        return player.storageFogCenter != null ? player.storageFogCenter : SectionPos.of(player);
    }

    public static void move(ServerPlayer player) {
        SectionPos old = player.storageFogCenter;
        var pos = player.blockPosition();
        if (old != null && old.x() == pos.getX() >> 4 && old.y() == pos.getY() >> 4 && old.z() == pos.getZ() >> 4) return;
        SectionPos next = SectionPos.of(pos);
        player.storageFogCenter = next;
        var loader = player.moonrise$getChunkLoader();
        if (old == null || loader == null) return;
        for (SectionPos anchor : new SectionPos[]{old, next}) {
            for (int x = anchor.x()-1; x <= anchor.x()+1; x++) for (int z = anchor.z()-1; z <= anchor.z()+1; z++) {
                boolean was = Math.abs(x-old.x()) <= 1 && Math.abs(z-old.z()) <= 1;
                boolean now = Math.abs(x-next.x()) <= 1 && Math.abs(z-next.z()) <= 1;
                if (was && now && (anchor == next || old.y() == next.y())) continue;
                if (!loader.getSentChunksRaw().contains(net.minecraft.world.level.ChunkPos.pack(x,z))) continue;
                LevelChunk chunk = player.level().getChunkSource().getChunkAtIfLoadedImmediately(x,z);
                if (chunk != null && changedView(chunk, old, next)) player.connection.send(packet(player, chunk));
            }
        }
    }

    private static boolean changedView(LevelChunk chunk, SectionPos old, SectionPos next) {
        int x = chunk.getPos().x(), z = chunk.getPos().z();
        for (int i = 0; i < chunk.getSectionsCount(); i++) {
            int y = chunk.getMinSectionY() + i;
            if (near(old,x,y,z) != near(next,x,y,z) && (deep(chunk.getLevel(),y)
                    || chunk.getSection(i).getStates().maybeHas(StorageFog::mask))) return true;
        }
        return false;
    }

    private static boolean hidden(ServerPlayer player, BlockPos pos) {
        return !near(center(player), pos.getX() >> 4, pos.getY() >> 4, pos.getZ() >> 4);
    }

    public static Packet<?> filter(ServerPlayer player, Packet<?> packet) {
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
        if (packet instanceof ClientboundLightUpdatePacket p && player.level().dimension() == Level.OVERWORLD) {
            return new ClientboundLightUpdatePacket(p, player);
        }
        if (packet instanceof ClientboundBlockEntityDataPacket p && hidden(player, p.getPos())
                && (deep(player.level(), p.getPos().getY() >> 4) || p.getType().validBlocks.stream().anyMatch(STORAGE::contains))) return null;
        if (packet instanceof ClientboundBlockEventPacket p && hidden(player, p.getPos())
                && (deep(player.level(), p.getPos().getY() >> 4) || mask(p.getBlock().defaultBlockState()))) return null;
        if (packet instanceof ClientboundBlockUpdatePacket p && hidden(player, p.getPos())) {
            int sy = p.getPos().getY() >> 4;
            if (deep(player.level(), sy)) return null;
            if (mask(p.getBlockState())) return new ClientboundBlockUpdatePacket(p.getPos(), filler(player.level(), sy));
        }
        if (packet instanceof ClientboundSectionBlocksUpdatePacket p) {
            SectionPos s = p.fogSection();
            if (!near(center(player), s.x(), s.y(), s.z())) {
                if (deep(player.level(), s.y())) return null;
                var states = new Short2ObjectOpenHashMap<BlockState>();
                p.runUpdates((pos, state) -> states.put(SectionPos.sectionRelativePos(pos), mask(state) ? filler(player.level(), s.y()) : state));
                return new ClientboundSectionBlocksUpdatePacket(s, states);
            }
        }
        return packet;
    }
}
