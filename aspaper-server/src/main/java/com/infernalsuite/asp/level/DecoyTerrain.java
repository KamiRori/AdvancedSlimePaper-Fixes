package com.infernalsuite.asp.level;

import java.io.IOException;
import java.util.List;
import java.util.Objects;
import java.util.WeakHashMap;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtOps;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.entity.BlockEntityTypes;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainerFactory;
import org.jspecify.annotations.Nullable;

/** Read-only captures of complete vanilla structures placed into stone in an isolated 26.2 world. */
public final class DecoyTerrain {
    private static final int CELL = 16; // chunks; an entire blueprint fits in one cell
    private static final Slice ROCK = new Slice(new BlockState[0], new int[0], List.of(), null);
    private static final Slice[] CHESTS = buriedChests();
    private static final List<Blueprint> STRUCTURES = List.of(
        read("mineshaft_1"), read("mineshaft_2"), read("stronghold_1"), read("stronghold_2"),
        read("trial_chambers_1"), read("trial_chambers_2"));

    private DecoyTerrain() {}

    public record Tile(int pos, BlockEntityType<?> type, @Nullable CompoundTag tag) {}

    public static final class Slice {
        private final BlockState[] palette;
        private final int[] blocks;
        public final List<Tile> tiles;
        public final byte @Nullable [] light;
        // Bounded by the number of different slices, not by player count or explored area.
        private final WeakHashMap<PalettedContainerFactory, LevelChunkSection[]> cache = new WeakHashMap<>();

        private Slice(BlockState[] palette, int[] blocks, List<Tile> tiles, byte @Nullable [] light) {
            this.palette = palette;
            this.blocks = blocks;
            this.tiles = tiles;
            this.light = light;
        }

        synchronized LevelChunkSection section(Level level, int sectionY) {
            var factory = level.palettedContainerFactory();
            var sections = cache.computeIfAbsent(factory, ignored -> new LevelChunkSection[2]);
            int variant = sectionY < 0 ? 1 : 0;
            if (sections[variant] == null) {
                var rock = variant == 1 ? Blocks.DEEPSLATE : Blocks.STONE;
                var states = new PalettedContainer<>(rock.defaultBlockState(), factory.blockStatesStrategy());
                for (int value : blocks) {
                    int pos = value >>> 16;
                    states.getAndSetUnchecked(pos & 15, pos >> 8, (pos >> 4) & 15, palette[value & 0xffff]);
                }
                sections[variant] = new LevelChunkSection(states, factory.createForBiomes());
            }
            return sections[variant];
        }
    }

    private record Blueprint(int width, int height, int depth, Slice[][][] sections) {}

    private static Blueprint read(String name) {
        try (var stream = DecoyTerrain.class.getResourceAsStream("/bomisu/decoys/" + name + ".nbt.gz")) {
            var root = NbtIo.readCompressed(Objects.requireNonNull(stream, name), NbtAccounter.create(32L << 20));
            int[] size = root.getIntArray("size").orElseThrow();
            var sections = new Slice[size[0]][size[1]][size[2]];
            BlockState[] palette = root.getListOrEmpty("palette").compoundStream()
                .map(state -> BlockState.CODEC.parse(NbtOps.INSTANCE, state).getOrThrow()).toArray(BlockState[]::new);
            root.getListOrEmpty("sections").compoundStream().forEach(section -> {
                int[] offset = section.getIntArray("offset").orElseThrow();
                var tiles = section.getListOrEmpty("entities").compoundStream().map(tile -> {
                    var type = BuiltInRegistries.BLOCK_ENTITY_TYPE.getValue(Identifier.parse(tile.getString("id").orElseThrow()));
                    var tag = tile.getCompoundOrEmpty("tag");
                    return new Tile(tile.getInt("pos").orElseThrow(), Objects.requireNonNull(type), tag.isEmpty() ? null : tag);
                }).toList();
                sections[offset[0]][offset[1]][offset[2]] = new Slice(palette, section.getIntArray("blocks").orElseThrow(),
                    tiles, section.getByteArray("light").orElse(null));
            });
            return new Blueprint(size[0], size[1], size[2], sections);
        } catch (IOException e) {
            throw new IllegalStateException("Cannot read decoy " + name, e);
        }
    }

    private static Slice[] buriedChests() {
        Slice[] variants = new Slice[128];
        for (int i = 0; i < variants.length; i++) {
            long random = mix(i + 1);
            // Leave rock on all six sides, including at the boundary with a real section.
            int x = 1 + pick(random, 14), z = 1 + pick(random >>> 16, 14), y = 1 + pick(random >>> 32, 14);
            int pos = y << 8 | z << 4 | x;
            var chest = Blocks.CHEST.defaultBlockState().setValue(ChestBlock.FACING, Direction.from2DDataValue((int)(random >>> 62)));
            variants[i] = new Slice(new BlockState[]{chest}, new int[]{pos << 16}, List.of(new Tile(pos, BlockEntityTypes.CHEST, null)), null);
        }
        return variants;
    }

    private static long mix(long n) {
        n = (n ^ (n >>> 30)) * 0xbf58476d1ce4e5b9L;
        n = (n ^ (n >>> 27)) * 0x94d049bb133111ebL;
        return n ^ (n >>> 31);
    }

    private static int pick(long bits, int count) {
        return (int) Long.remainderUnsigned(bits, count);
    }

    public static Slice slice(Level level, long salt, int cx, int sy, int cz) {
        int bottom = level.getMinSectionY();
        int top = Math.floorDiv(level.getSeaLevel() - 8, 16); // exclusive
        if (sy <= bottom || sy >= top) return ROCK;
        long seed = mix(salt ^ ((long)Math.floorDiv(cx, CELL) * 341873128712L) ^ ((long)Math.floorDiv(cz, CELL) * 132897987541L));
        Blueprint layout = STRUCTURES.get(pick(seed, STRUCTURES.size()));
        int verticalChoices = top - bottom - layout.height;
        if ((seed & 3) != 0 && verticalChoices > 0) {
            long offsets = mix(seed);
            int x = Math.floorMod(cx, CELL) - pick(offsets, CELL - layout.width + 1);
            int z = Math.floorMod(cz, CELL) - pick(offsets >>> 20, CELL - layout.depth + 1);
            int y = sy - (bottom + 1 + pick(offsets >>> 40, verticalChoices));
            if (x >= 0 && x < layout.width && y >= 0 && y < layout.height && z >= 0 && z < layout.depth) {
                Slice section = layout.sections[x][y][z];
                if (section != null) return section;
            }
        }
        long chest = mix(salt ^ (cx * 73428767L) ^ (cz * 912931L) ^ (sy * 357239L));
        return (chest & 31) == 0 ? CHESTS[pick(chest >>> 5, CHESTS.length)] : ROCK;
    }
}
