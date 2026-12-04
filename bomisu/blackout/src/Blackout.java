package pl.bomisu.blackout;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import org.bukkit.GameMode;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDismountEvent;
import org.bukkit.event.entity.EntityMountEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.event.player.PlayerResourcePackStatusEvent;
import org.bukkit.plugin.java.JavaPlugin;

public final class Blackout extends JavaPlugin implements Listener {
    private static final UUID PACK = UUID.fromString("78a94407-a7b1-42eb-8659-738e3464e312");
    private static final String PATH = "/Bomisu.zip";
    private static final long SCREEN_UPDATE_TICKS = 10L;
    private final Map<UUID, World> shownIn = new HashMap<>();
    private PrivateScreen screen;
    private HttpServer http;

    @Override public void onEnable() {
        try {
            byte[] zip = Files.readAllBytes(getDataFolder().toPath().resolve("Bomisu.zip"));
            http = HttpServer.create(new InetSocketAddress("127.0.0.1", 25573), 0);
            http.createContext(PATH, exchange -> {
                try (exchange) {
                    if (!exchange.getRequestURI().getPath().equals(PATH)) {
                        exchange.sendResponseHeaders(404, -1);
                        return;
                    }
                    exchange.getResponseHeaders().set("Content-Type", "application/zip");
                    exchange.sendResponseHeaders(200, zip.length);
                    exchange.getResponseBody().write(zip);
                }
            });
            http.start();
        } catch (IOException e) {
            throw new IllegalStateException("Cannot serve Bomisu.zip on localhost:25573", e);
        }
        getServer().getPluginManager().registerEvents(this, this);
        screen = new PrivateScreen(getServer().getWorlds().getFirst().getSpawnLocation());
        getServer().getScheduler().runTaskTimer(this, () -> {
            for (Player p : getServer().getOnlinePlayers()) update(p);
        }, 1L, SCREEN_UPDATE_TICKS);
    }

    @EventHandler public void join(PlayerJoinEvent e) {
        if (e.getPlayer().getResourcePackStatus() != PlayerResourcePackStatusEvent.Status.SUCCESSFULLY_LOADED) {
            e.getPlayer().kickPlayer("Włącz wymaganą paczkę Bomisu i połącz się ponownie.");
        }
    }
    @EventHandler public void quit(PlayerQuitEvent e) {
        shownIn.remove(e.getPlayer().getUniqueId());
    }
    @EventHandler public void respawn(PlayerRespawnEvent e) {
        hide(e.getPlayer());
    }
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void mount(EntityMountEvent e) {
        if (e.getMount() instanceof Player p) refreshPassengers(p);
    }
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void dismount(EntityDismountEvent e) {
        if (e.getDismounted() instanceof Player p) refreshPassengers(p);
    }

    private void refreshPassengers(Player p) {
        // The vanilla tracker sends the real passenger list after a mount change.
        getServer().getScheduler().runTask(this, () -> {
            if (p.isOnline() && shownIn.get(p.getUniqueId()) == p.getWorld()) screen.reattach(p);
        });
    }

    @EventHandler public void packStatus(PlayerResourcePackStatusEvent e) {
        if (!PACK.equals(e.getID())) return;
        Player p = e.getPlayer();
        switch (e.getStatus()) {
            case SUCCESSFULLY_LOADED, ACCEPTED, DOWNLOADED -> {}
            default -> p.kickPlayer("Paczka Bomisu jest wymagana: " + e.getStatus());
        }
        getLogger().info(e.getPlayer().getName() + ": pack " + e.getStatus());
    }

    private void update(Player p) {
        UUID id = p.getUniqueId();
        if (p.isDead() || p.getGameMode() == GameMode.SPECTATOR) {
            hide(p);
            return;
        }
        World world = p.getWorld();
        World previous = shownIn.get(id);
        if (previous == world) return;
        if (previous != null) screen.hide(p);
        screen.show(p);
        shownIn.put(id, world);
    }

    private void hide(Player p) {
        if (shownIn.remove(p.getUniqueId()) != null) screen.hide(p);
    }

    @Override public void onDisable() {
        getServer().getOnlinePlayers().forEach(this::hide);
        if (http != null) http.stop(0);
    }
}
