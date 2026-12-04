package pl.bomisu.blackout;

import io.netty.buffer.Unpooled;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.*;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.phys.Vec3;
import org.bukkit.Color;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.craftbukkit.entity.CraftEntity;
import org.bukkit.craftbukkit.entity.CraftPlayer;
import org.bukkit.entity.Display;
import org.bukkit.entity.ItemDisplay;
import org.bukkit.entity.Player;
import org.bukkit.entity.TextDisplay;
import org.bukkit.inventory.ItemStack;

/** Client-only passengers share one moving anchor. No display is added to a server world. */
final class PrivateScreen {
    private record Part(int id, UUID uuid, EntityType<?> type, ClientboundSetEntityDataPacket metadata) {
        Part(Display display) {
            this(display.getEntityId(), display.getUniqueId(), ((CraftEntity) display).getHandle().getType(),
                new ClientboundSetEntityDataPacket(display.getEntityId(), Objects.requireNonNull(
                    ((CraftEntity) display).getHandle().getEntityData().getNonDefaultValues())));
        }
    }

    private final List<Part> parts = new ArrayList<>();
    private final ClientboundSetPassengersPacket mount;
    private final ClientboundRemoveEntitiesPacket remove;

    PrivateScreen(Location origin) {
        TextDisplay marker = origin.getWorld().createEntity(origin, TextDisplay.class);
        marker.setText(" ");
        marker.setSeeThrough(true);
        marker.setDefaultBackground(false);
        marker.setBackgroundColor(Color.fromARGB(16, 29, 163, 91));
        marker.setViewRange(64);
        add(marker);
        addPanel(origin, material(Material.BLACK_CONCRETE), 0, 0, -2f, 48, 30, 0.06f, false);
        ItemStack white = material(Material.WHITE_CONCRETE);
        for (var stroke : ScreenLettering.STROKES) {
            addPanel(origin, white, stroke.x(), stroke.y(), -1.85f, stroke.width(), stroke.height(), 0.025f, true);
        }
        int[] ids = parts.stream().mapToInt(Part::id).toArray();
        remove = new ClientboundRemoveEntitiesPacket(ids);
        mount = passengers(ids[0], Arrays.copyOfRange(ids, 1, ids.length));
    }

    private static ClientboundSetPassengersPacket passengers(int vehicle, int[] riders) {
        // The public entity-based constructor cannot include client-only passengers.
        FriendlyByteBuf buffer = new FriendlyByteBuf(Unpooled.buffer());
        try {
            buffer.writeVarInt(vehicle);
            buffer.writeVarIntArray(riders);
            return ClientboundSetPassengersPacket.STREAM_CODEC.decode(buffer);
        } finally {
            buffer.release();
        }
    }

    private void add(Display display) {
        display.setInvisible(true); // Display models still render; F3+B skips their debug arrows.
        display.setGravity(false);
        display.setBillboard(Display.Billboard.CENTER);
        parts.add(new Part(display));
    }

    private static ItemStack material(Material material) {
        ItemStack item = new ItemStack(material);
        item.editMeta(meta -> {
            var data = meta.getCustomModelDataComponent();
            data.setStrings(List.of("bomisu:pack_screen"));
            meta.setCustomModelDataComponent(data);
        });
        return item;
    }

    private void addPanel(Location origin, ItemStack item, float x, float y, float z,
                          float width, float height, float depth, boolean fullBright) {
        ItemDisplay display = origin.getWorld().createEntity(origin, ItemDisplay.class);
        display.setItemDisplayTransform(ItemDisplay.ItemDisplayTransform.NONE);
        display.setItemStack(item);
        if (fullBright) display.setBrightness(new Display.Brightness(15, 15));
        var transform = display.getTransformation();
        transform.getScale().set(width, height, depth);
        transform.getTranslation().set(x, y, z);
        display.setTransformation(transform);
        add(display);
    }

    // The local client positions this passenger with the body on every movement tick,
    // independently of the server sampling interval and of a detached camera.
    private ClientboundSetPassengersPacket attachToBody(Player player) {
        var body = ((CraftPlayer) player).getHandle();
        var realPassengers = body.getPassengers();
        int[] riders = new int[realPassengers.size() + 1];
        for (int i = 0; i < realPassengers.size(); i++) riders[i] = realPassengers.get(i).getId();
        riders[realPassengers.size()] = parts.getFirst().id();
        return passengers(body.getId(), riders);
    }

    void show(Player player) {
        Location eye = player.getEyeLocation();
        List<Packet<? super ClientGamePacketListener>> packets = new ArrayList<>(2 * parts.size() + 2);
        for (Part part : parts) {
            packets.add(new ClientboundAddEntityPacket(part.id(), part.uuid(), eye.getX(), eye.getY(), eye.getZ(),
                0, 0, part.type(), 0, Vec3.ZERO, 0));
            packets.add(part.metadata());
        }
        packets.add(mount);
        packets.add(attachToBody(player));
        ((CraftPlayer) player).getHandle().connection.send(new ClientboundBundlePacket(packets));
    }

    void reattach(Player player) {
        ((CraftPlayer) player).getHandle().connection.send(attachToBody(player));
    }

    void hide(Player player) {
        ((CraftPlayer) player).getHandle().connection.send(remove);
    }
}
