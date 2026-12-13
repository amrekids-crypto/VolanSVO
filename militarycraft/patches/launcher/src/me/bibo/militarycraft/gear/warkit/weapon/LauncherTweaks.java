package me.bibo.militarycraft.gear.warkit.weapon;

import me.bibo.militarycraft.gear.warkit.WarKitRuntime;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.ArmorStand;
import org.bukkit.entity.BlockDisplay;
import org.bukkit.entity.Entity;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.util.BoundingBox;

import java.util.Map;
import java.util.Set;
import java.lang.reflect.Field;
import org.bukkit.event.HandlerList;
import org.bukkit.plugin.RegisteredListener;
import me.bibo.militarycraft.vehicles.drone.DroneRuntime;
import me.bibo.militarycraft.vehicles.drone.drone.Drone;
import me.bibo.militarycraft.vehicles.drone.drone.DroneManager;
import me.bibo.militarycraft.vehicles.drone.listeners.DamageListener;
import java.util.WeakHashMap;

/**
 * Правки гранатомёта (патч VolanSVO):
 * 1) 10 зарядов, обычной перезарядки нет: по 1 заряду раз в 20 с, пока гранатомёт лежит у игрока в инвентаре;
 * 2) граната гранатомёта взрывается сразу, как только оказывается в 2 блоках от живого существа
 *    или в 3 блоках от любого дрона, а её взрыв сбивает любой дрон в 5 блоках.
 */
public final class LauncherTweaks {

    public static final int MAG = 10;
    private static final long REGEN_MS = 20_000L;
    private static final double PROXIMITY = 2.0;
    private static final NamespacedKey NEXT = new NamespacedKey("warkit", "gl_next_charge");

    private static WarKitRuntime rt;
    private static long lastScan;
    /** Граната -> выпущена ли из гранатомёта (ручные гранаты не трогаем). */
    private static final Map<BlockDisplay, Boolean> fromLauncher = new WeakHashMap<>();

    private LauncherTweaks() {}

    /** Ёмкость магазина из конфига заменяем на 10. */
    public static int mag(int configured) {
        return MAG;
    }

    /** Обычная перезарядка гранатомёту не положена: true - отменить. */
    public static boolean blockReload(String weapon) {
        return Weapons.GRENADE_LAUNCHER.equals(weapon);
    }

    private static boolean isLauncher(ItemStack it) {
        if (rt == null || it == null || it.getType().isAir()) return false;
        try {
            return Weapons.GRENADE_LAUNCHER.equals(rt.items().id(it));
        } catch (Throwable t) {
            return false;
        }
    }

    /** Из Ticker (раз в 10 тиков): раз в секунду начисляем заряды. */
    public static void tick(WarKitRuntime runtime) {
        rt = runtime;
        C4Key.register(runtime);
        ArmorCloak.register(runtime);
        long now = System.currentTimeMillis();
        if (now - lastScan < 1000) return;
        lastScan = now;
        Weapons w = runtime.weapons();
        for (Player p : Bukkit.getOnlinePlayers()) {
            PlayerInventory inv = p.getInventory();
            ItemStack[] c = inv.getContents();
            for (int i = 0; i < c.length; i++) {
                ItemStack it = c[i];
                if (!isLauncher(it)) continue;
                try { ownCooldown(inv, i, it); } catch (Throwable ignored) {}
                try { regen(w, inv, i, it, now); } catch (Throwable ignored) {}
            }
        }
    }

    private static final NamespacedKey CD_GROUP = new NamespacedKey("warkit", "grenade_launcher");

    /**
     * Своя группа перезарядки. Гранатомёт сделан на алмазной мотыге, и без группы его кулдаун
     * общий со всеми мотыгами без группы (дробовик ExecutableItems ставит SET_ITEM_COOLDOWN
     * material:DIAMOND_HOE). С группой Player.setCooldown(ItemStack) MilitaryCraft бьёт только по ней.
     */
    private static void ownCooldown(PlayerInventory inv, int slot, ItemStack it) {
        ItemMeta m = it.getItemMeta();
        if (m.hasUseCooldown() && CD_GROUP.equals(m.getUseCooldown().getCooldownGroup())) return;
        org.bukkit.inventory.meta.components.UseCooldownComponent cd = m.getUseCooldown();
        cd.setCooldownSeconds(0.05f); // ванильная ПКМ мотыгой даёт максимум 1 тик
        cd.setCooldownGroup(CD_GROUP);
        m.setUseCooldown(cd);
        it.setItemMeta(m);
        inv.setItem(slot, it);
    }

    private static void regen(Weapons w, PlayerInventory inv, int slot, ItemStack it, long now) {
        int ammo = w.hasAmmoTag(it) ? w.getAmmo(it) : 0;
        ItemMeta m = it.getItemMeta();
        Long next = m.getPersistentDataContainer().get(NEXT, PersistentDataType.LONG);
        if (ammo >= MAG) {
            if (next == null) return;
            m.getPersistentDataContainer().remove(NEXT);
            it.setItemMeta(m);
            inv.setItem(slot, it);
            return;
        }
        if (next == null) {
            m.getPersistentDataContainer().set(NEXT, PersistentDataType.LONG, now + REGEN_MS);
            it.setItemMeta(m);
            inv.setItem(slot, it);
            return;
        }
        if (now < next) return;
        w.setAmmo(it, Math.min(MAG, ammo + 1));
        m = it.getItemMeta();
        if (ammo + 1 < MAG) m.getPersistentDataContainer().set(NEXT, PersistentDataType.LONG, now + REGEN_MS);
        else m.getPersistentDataContainer().remove(NEXT);
        it.setItemMeta(m);
        inv.setItem(slot, it);
    }

    /**
     * Из GrenadeService$2.run вместо проверки t >= fuseTicks: true - взрывать сейчас.
     * Граната гранатомёта взрывается в 2 блоках от живого существа и в 3 блоках от любого
     * дрона, а её взрыв сбивает любой дрон в 5 блоках (БПЛА MilitaryCraft, FPV, самонаводка, бомбила).
     */
    public static boolean due(int t, int fuseTicks, BlockDisplay proj, Player shooter) {
        Boolean gl = null;
        if (proj != null && proj.isValid()) {
            gl = fromLauncher.get(proj);
            if (gl == null) {
                gl = shooter != null && isLauncher(shooter.getInventory().getItemInMainHand());
                fromLauncher.put(proj, gl);
            }
        }
        boolean launcher = gl != null && gl;
        if (t >= fuseTicks) {
            if (launcher) killDrones(proj.getLocation(), shooter);
            return true;
        }
        if (!launcher) return false;
        Location l = proj.getLocation();
        boolean boom = nearDrone(l, shooter);
        if (!boom) {
            for (Entity e : proj.getNearbyEntities(PROXIMITY + 2, PROXIMITY + 3, PROXIMITY + 2)) {
                if (!(e instanceof LivingEntity) || e instanceof ArmorStand || e.isDead()) continue;
                if (e instanceof Player && ((Player) e).getGameMode() == GameMode.SPECTATOR) continue;
                if (shooter != null && e.getUniqueId().equals(shooter.getUniqueId())) continue; // от самого стрелка не срабатывает
                if (distToBox(e.getBoundingBox(), l.getX(), l.getY(), l.getZ()) <= PROXIMITY) { boom = true; break; }
            }
        }
        if (boom) killDrones(l, shooter);
        return boom;
    }

    // ------------------------------------------------------------------ дроны

    private static final double DRONE_FUSE = 3.0, DRONE_KILL = 5.0;
    private static DroneManager droneMgr;
    private static long droneMgrAt;

    /** DroneManager модуля БПЛА: берём из его зарегистрированного DamageListener (поле plugin). */
    private static DroneManager drones() {
        long now = System.currentTimeMillis();
        if (droneMgr != null || now - droneMgrAt < 5000) return droneMgr;
        droneMgrAt = now;
        try {
            for (RegisteredListener r : HandlerList.getRegisteredListeners(Bukkit.getPluginManager().getPlugin("MilitaryCraft"))) {
                if (!(r.getListener() instanceof DamageListener)) continue;
                Field f = DamageListener.class.getDeclaredField("plugin");
                f.setAccessible(true);
                DroneRuntime rt = (DroneRuntime) f.get(r.getListener());
                droneMgr = rt.drones();
                break;
            }
        } catch (Throwable ignored) {}
        return droneMgr;
    }

    /** Тег дрона ExecutableItems: стойка или «коробка» (её смерть сбивает дрон), пилот FPV/бомбилы. */
    private static boolean eiDrone(Entity e) {
        Set<String> t = e.getScoreboardTags();
        if (t.isEmpty()) return false;
        if (t.contains("dronestand") || t.contains("minidronest") || t.contains("minidronebox") || t.contains("fpvbox")) return true;
        return e instanceof Player && ((Player) e).getGameMode() == GameMode.SPECTATOR && (t.contains("fpvfly") || t.contains("bombfly"));
    }

    private static boolean own(Entity e, Player shooter) {
        if (shooter == null) return false;
        if (e.getUniqueId().equals(shooter.getUniqueId())) return true;
        String n = shooter.getName();
        Set<String> t = e.getScoreboardTags();
        return t.contains(n + "mdrone") || t.contains(n + "mdrbox") || t.contains(n + "fpvbox");
    }

    private static boolean nearDrone(Location l, Player shooter) {
        DroneManager m = drones();
        if (m != null) {
            try {
                for (Drone d : m.all()) {
                    Location a = d.anchor();
                    if (a != null && a.getWorld() == l.getWorld() && a.distanceSquared(l) <= DRONE_FUSE * DRONE_FUSE) return true;
                }
            } catch (Throwable ignored) {}
        }
        for (Entity e : l.getWorld().getNearbyEntities(l, DRONE_FUSE + 1, DRONE_FUSE + 1, DRONE_FUSE + 1)) {
            if (!eiDrone(e) || own(e, shooter)) continue;
            if (distToBox(e.getBoundingBox(), l.getX(), l.getY(), l.getZ()) <= DRONE_FUSE) return true;
        }
        return false;
    }

    /** Взрыв гранаты гранатомёта: любой дрон в DRONE_KILL блоках сбит. */
    private static void killDrones(Location l, Player shooter) {
        if (l == null || l.getWorld() == null) return;
        DroneManager m = drones();
        if (m != null) {
            try {
                for (Drone d : new java.util.ArrayList<Drone>(m.all())) {
                    Location a = d.anchor();
                    if (a == null || a.getWorld() != l.getWorld() || a.distanceSquared(l) > DRONE_KILL * DRONE_KILL) continue;
                    d.damage(Math.max(1000.0, d.maxHealth() * 100));
                }
            } catch (Throwable ignored) {}
        }
        for (Entity e : l.getWorld().getNearbyEntities(l, DRONE_KILL + 1, DRONE_KILL + 1, DRONE_KILL + 1)) {
            if (!eiDrone(e) || own(e, shooter)) continue;
            if (distToBox(e.getBoundingBox(), l.getX(), l.getY(), l.getZ()) > DRONE_KILL) continue;
            Set<String> t = e.getScoreboardTags();
            try {
                if (e instanceof Player) {
                    Player pilot = (Player) e;
                    // FPV: убиваем его коробку - предмет сам вернёт пилота. Бомбилу сажает VolanSVO по тегу.
                    for (Entity b : pilot.getWorld().getEntities()) {
                        if (b.getScoreboardTags().contains(pilot.getName() + "fpvbox")) kill(b, shooter);
                    }
                    if (t.contains("bombfly")) pilot.addScoreboardTag("drone_shotdown");
                } else if (t.contains("fpvbox") || t.contains("minidronebox")) {
                    kill(e, shooter);
                } else if (t.contains("minidronest")) {
                    // Самонаводка: сбивает её смерть коробки (VolanSVO MiniDroneDriver).
                    for (String tag : t) {
                        if (!tag.endsWith("mdrone")) continue;
                        String box = tag.substring(0, tag.length() - 6) + "mdrbox";
                        for (Entity b : e.getNearbyEntities(4, 4, 4)) if (b.getScoreboardTags().contains(box)) kill(b, shooter);
                    }
                }
            } catch (Throwable ignored) {}
        }
    }

    private static void kill(Entity e, Player shooter) {
        if (!(e instanceof LivingEntity) || e.isDead()) return;
        LivingEntity le = (LivingEntity) e;
        le.setInvulnerable(false);
        le.damage(1000.0, shooter);
        if (!le.isDead()) le.setHealth(0);
    }

    private static double distToBox(BoundingBox b, double x, double y, double z) {
        double dx = Math.max(0, Math.max(b.getMinX() - x, x - b.getMaxX()));
        double dy = Math.max(0, Math.max(b.getMinY() - y, y - b.getMaxY()));
        double dz = Math.max(0, Math.max(b.getMinZ() - z, z - b.getMaxZ()));
        return Math.sqrt(dx * dx + dy * dy + dz * dz);
    }
}
