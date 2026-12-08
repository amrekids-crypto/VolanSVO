package dev.volansvo.svo.listeners;

import dev.volansvo.svo.VolanSVO;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.plugin.Plugin;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Портал «Воля Аллаха» (плагин AllahRift) переносит в точки из своего конфига, а они заданы под
 * карту «Восток». На других картах (Донбасс) это место за барьером: перехватываем такой телепорт
 * в игровом мире и переносим в воздух над центром зоны. Медленное падение AllahRift выдаёт сам.
 */
public final class AllahRiftListener implements Listener {

    private final VolanSVO plugin;

    public AllahRiftListener(VolanSVO plugin) {
        this.plugin = plugin;
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onTeleport(PlayerTeleportEvent e) {
        if (e.getCause() != PlayerTeleportEvent.TeleportCause.PLUGIN) return;
        Location to = e.getTo();
        if (to == null || to.getWorld() == null) return;
        if (!plugin.getGameManager().isGameActive()) return;
        dev.volansvo.svo.maps.MapData map = plugin.getMapManager().getActiveMap();
        if (map == null || "east".equals(map.getId())) return;
        World gw = plugin.getWorldManager().getGameWorld();
        if (gw == null || !to.getWorld().equals(gw)) return;
        if (!isRiftTarget(to)) return;
        e.setTo(aboveCenter(gw, to));
    }

    /** Точка совпадает с одной из целей AllahRift (target.locations). */
    private boolean isRiftTarget(Location to) {
        Plugin rift = Bukkit.getPluginManager().getPlugin("AllahRift");
        if (rift == null) return false;
        List<Map<?, ?>> list = rift.getConfig().getMapList("target.locations");
        for (Map<?, ?> m : list) {
            double x = num(m.get("x")), z = num(m.get("z"));
            if (Math.abs(to.getX() - x) < 1.01 && Math.abs(to.getZ() - z) < 1.01) return true;
        }
        return false;
    }

    private static double num(Object o) {
        return o instanceof Number ? ((Number) o).doubleValue() : Double.NaN;
    }

    /** Воздух в 60 блоках над землёй у центра зоны (со сдвигом до 12 блоков, чтобы не падать друг на друга). */
    private static Location aboveCenter(World w, Location keepLook) {
        Location c = w.getWorldBorder().getCenter();
        ThreadLocalRandom r = ThreadLocalRandom.current();
        double a = r.nextDouble() * Math.PI * 2, d = r.nextDouble() * 12;
        int x = (int) Math.floor(c.getX() + Math.cos(a) * d), z = (int) Math.floor(c.getZ() + Math.sin(a) * d);
        w.getChunkAt(x >> 4, z >> 4);
        // Землю ищем снизу от высоты лобби: над центром висят лобби и столб барьеров.
        int y = Math.min(w.getMaxHeight() - 1, 300);
        while (y > w.getMinHeight() + 1) {
            Material m = w.getBlockAt(x, y, z).getType();
            if (!m.isAir() && m != Material.BARRIER && !w.getBlockAt(x, y, z).isPassable()) break;
            y--;
        }
        return new Location(w, x + 0.5, Math.min(y + 61, 300), z + 0.5, keepLook.getYaw(), keepLook.getPitch());
    }
}
