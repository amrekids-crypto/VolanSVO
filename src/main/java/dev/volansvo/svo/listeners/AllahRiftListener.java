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

    private static final org.bukkit.NamespacedKey RIFT_KEY = new org.bukkit.NamespacedKey("allahrift", "rift_item");
    /** Вне СВО: высота над пределом строительства, куда уносит разлом, и разброс по горизонтали. */
    private static final int ABOVE_BUILD = 30, SPREAD_MIN = 10, SPREAD_MAX = 40;
    /** Игроки, которых разлом унёс вне СВО: медленное падение держится, пока не коснутся блока. */
    private final java.util.Map<java.util.UUID, Long> floating = new java.util.HashMap<>();
    private org.bukkit.scheduler.BukkitTask floatTask;

    /** В Незере разлом не открывается (AllahRift слушает с ignoreCancelled, книга не тратится). */
    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onRiftUse(org.bukkit.event.player.PlayerInteractEvent e) {
        if (e.getAction() != org.bukkit.event.block.Action.RIGHT_CLICK_BLOCK) return;
        if (e.getPlayer().getWorld().getEnvironment() != World.Environment.NETHER) return;
        org.bukkit.inventory.ItemStack it = e.getItem();
        if (it == null || !it.hasItemMeta() || !it.getItemMeta().getPersistentDataContainer().has(RIFT_KEY)) return;
        e.setCancelled(true);
        e.getPlayer().sendActionBar(net.kyori.adventure.text.Component.text("В незере Аллах не поможет",
            net.kyori.adventure.text.format.NamedTextColor.RED));
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onTeleport(PlayerTeleportEvent e) {
        if (e.getCause() != PlayerTeleportEvent.TeleportCause.PLUGIN) return;
        Location to = e.getTo();
        if (to == null || to.getWorld() == null) return;
        if (!inSvoGame(to.getWorld())) {
            // обычное выживание: на 30 блоков выше предела строительства над игроком, со сдвигом 10-40 блоков
            if (!isRiftTarget(to)) return;
            if (e.getFrom().getWorld().getEnvironment() == World.Environment.NETHER) {
                e.setCancelled(true);
                return;
            }
            e.setTo(aboveSelf(e.getFrom()));
            startFloat(e.getPlayer());
            return;
        }
        dev.volansvo.svo.maps.MapData map = plugin.getMapManager().getActiveMap();
        if (map == null || "east".equals(map.getId())) return;
        World gw = plugin.getWorldManager().getGameWorld();
        if (gw == null || !to.getWorld().equals(gw)) return;
        if (!isRiftTarget(to)) return;
        e.setTo(aboveCenter(gw, to));
    }

    /** Идёт игра СВО и это её мир: там свои правила (точки карты «Восток» или воздух над центром зоны). */
    private boolean inSvoGame(World w) {
        if (!plugin.getGameManager().isGameActive()) return false;
        World gw = plugin.getWorldManager().getGameWorld();
        return gw != null && gw.equals(w);
    }

    private static Location aboveSelf(Location from) {
        World w = from.getWorld();
        ThreadLocalRandom r = ThreadLocalRandom.current();
        double a = r.nextDouble() * Math.PI * 2, d = SPREAD_MIN + r.nextDouble() * (SPREAD_MAX - SPREAD_MIN);
        return new Location(w, from.getX() + Math.cos(a) * d, w.getMaxHeight() + ABOVE_BUILD,
            from.getZ() + Math.sin(a) * d, from.getYaw(), from.getPitch());
    }

    private void startFloat(org.bukkit.entity.Player p) {
        floating.put(p.getUniqueId(), System.currentTimeMillis());
        if (floatTask != null && !floatTask.isCancelled()) return;
        floatTask = Bukkit.getScheduler().runTaskTimer(plugin, () -> {
            long now = System.currentTimeMillis();
            java.util.Iterator<java.util.Map.Entry<java.util.UUID, Long>> it = floating.entrySet().iterator();
            while (it.hasNext()) {
                java.util.Map.Entry<java.util.UUID, Long> en = it.next();
                org.bukkit.entity.Player pl = Bukkit.getPlayer(en.getKey());
                if (pl == null || pl.isDead()) {
                    it.remove();
                    continue;
                }
                boolean early = now - en.getValue() < 1000; // первую секунду не проверяем землю: телепорт ещё доходит
                boolean landed = !early && (pl.isOnGround() || pl.isInWater() || pl.isInLava() || pl.isInsideVehicle()
                    || pl.isFlying() || pl.isGliding() || pl.isClimbing());
                if (landed || now - en.getValue() > 600_000) {
                    pl.removePotionEffect(org.bukkit.potion.PotionEffectType.SLOW_FALLING);
                    it.remove();
                    continue;
                }
                org.bukkit.potion.PotionEffect cur = pl.getPotionEffect(org.bukkit.potion.PotionEffectType.SLOW_FALLING);
                if (cur == null || (!cur.isInfinite() && cur.getDuration() < 60))
                    pl.addPotionEffect(new org.bukkit.potion.PotionEffect(org.bukkit.potion.PotionEffectType.SLOW_FALLING, 200, 0, false, false, true));
            }
            if (floating.isEmpty() && floatTask != null) {
                floatTask.cancel();
                floatTask = null;
            }
        }, 2L, 2L);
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
