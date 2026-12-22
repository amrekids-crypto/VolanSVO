package dev.volansvo.svo.bots;

import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.plugin.RegisteredListener;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Collection;
import java.util.Collections;
import java.util.UUID;

/**
 * ПВО MilitaryCraft (модуль antiair, команда /pvo). Исходников плагина нет, поэтому всё через
 * рефлексию по публичным методам его классов:
 *  - предмет-установщик: PDC antiaircraft:antiair_item, ставится ПКМ по блоку;
 *  - турель: TurretManager (через AntiAirRuntime), Turret.owner/anchor/fuelCount/burnTime/mode;
 *  - панель (ПКМ по турели): инвентарь с держателем TurretMenu, слот топлива 11, режим СВО - 16.
 * Топливо в панель кладём углём (обычный, древесный, блок угля). По умолчанию турель в режиме
 * «фантомы»: игрок переключает её на «СВО», иначе по людям она не стреляет.
 */
final class PvoKit {

    private PvoKit() {}

    static final int MAX_FUEL = 64;

    static boolean isTurretItem(ItemStack it) {
        if (it == null || !it.hasItemMeta()) return false;
        for (NamespacedKey k : it.getItemMeta().getPersistentDataContainer().getKeys())
            if (k.getKey().equals("antiair_item") && k.getNamespace().equals("antiaircraft")) return true;
        return false;
    }

    static boolean isCoal(Material m) {
        return m == Material.COAL || m == Material.CHARCOAL || m == Material.COAL_BLOCK;
    }

    /** Сколько угля при себе (блок угля - за девять). */
    static int coal(PlayerInventory inv) {
        int n = 0;
        for (int i = 0; i < 36; i++) {
            ItemStack it = inv.getItem(i);
            if (it == null || it.hasItemMeta() || !isCoal(it.getType())) continue;
            n += it.getAmount() * (it.getType() == Material.COAL_BLOCK ? 9 : 1);
        }
        return n;
    }

    static int itemSlot(PlayerInventory inv) {
        for (int i = 0; i < 36; i++) if (isTurretItem(inv.getItem(i))) return i;
        return -1;
    }

    // ------------------------------------------------------------------ доступ к модулю

    private static Object runtime;
    private static long runtimeAt;

    /** AntiAirRuntime: берём у зарегистрированного InteractionListener ПВО (поле plugin). */
    private static Object runtime() {
        long t = System.currentTimeMillis();
        if (runtime != null && t - runtimeAt < 60_000) return runtime;
        runtime = null;
        runtimeAt = t;
        try {
            for (RegisteredListener rl : PlayerInteractEntityEvent.getHandlerList().getRegisteredListeners()) {
                Listener l = rl.getListener();
                if (!l.getClass().getName().endsWith(".antiair.listeners.InteractionListener")) continue;
                Field f = l.getClass().getDeclaredField("plugin");
                f.setAccessible(true);
                runtime = f.get(l);
                break;
            }
        } catch (Throwable ignored) {}
        return runtime;
    }

    static boolean available() {
        return runtime() != null;
    }

    private static Boolean allySafe;

    /** В MilitaryCraft стоит патч AllyGuard: турель не бьёт тех, у кого тот же svoteam, что у хозяина. */
    static boolean allySafe() {
        if (allySafe != null) return allySafe;
        Object r = runtime();
        if (r == null) return false;
        try {
            Class.forName("me.bibo.militarycraft.weapons.antiair.combat.AllyGuard", false, r.getClass().getClassLoader());
            allySafe = true;
        } catch (Throwable e) {
            allySafe = false;
        }
        return allySafe;
    }

    private static Object call(Object o, String name, Object... args) {
        if (o == null) return null;
        try {
            for (Method m : o.getClass().getMethods()) {
                if (!m.getName().equals(name) || m.getParameterCount() != args.length) continue;
                return m.invoke(o, args);
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static Object manager() {
        return call(runtime(), "turrets");
    }

    private static Collection<?> all() {
        Object c = call(manager(), "all");
        return c instanceof Collection ? (Collection<?>) c : Collections.emptyList();
    }

    static Collection<?> turrets() {
        return all();
    }

    static UUID id(Object t) {
        Object o = call(t, "id");
        return o instanceof UUID ? (UUID) o : null;
    }

    static UUID owner(Object t) {
        Object o = call(t, "owner");
        return o instanceof UUID ? (UUID) o : null;
    }

    static Location anchor(Object t) {
        Object o = call(t, "anchor");
        return o instanceof Location ? (Location) o : null;
    }

    static boolean active(Object t) {
        return Boolean.TRUE.equals(call(t, "isActive"));
    }

    static int fuelCount(Object t) {
        Object o = call(t, "fuelCount");
        return o instanceof Integer ? (Integer) o : 0;
    }

    static int burnTime(Object t) {
        Object o = call(t, "burnTime");
        return o instanceof Integer ? (Integer) o : 0;
    }

    static boolean svoMode(Object t) {
        Object o = call(t, "mode");
        return o instanceof Enum && ((Enum<?>) o).name().equals("SVO");
    }

    /**
     * Опасные для p турели в радиусе r: чужие, рабочие, с топливом. Союзные опасны, только если
     * в MilitaryCraft нет патча AllyGuard. Точка - центр основания.
     */
    static java.util.List<Location> hostile(Player p, double r, java.util.function.Predicate<UUID> ally) {
        java.util.List<Location> out = new java.util.ArrayList<Location>();
        Location me = p.getLocation();
        boolean safe = allySafe();
        for (Object t : all()) {
            UUID o = owner(t);
            if (o == null || o.equals(p.getUniqueId()) || safe && ally.test(o) || !active(t)) continue;
            if (fuelCount(t) <= 0 && burnTime(t) <= 0) continue; // пустая молчит
            Location a = anchor(t);
            if (a == null || !me.getWorld().equals(a.getWorld()) || a.distanceSquared(me) > r * r) continue;
            out.add(new Location(a.getWorld(), a.getBlockX() + 0.5, a.getBlockY(), a.getBlockZ() + 0.5));
        }
        return out;
    }

    /** Ближайшая своя турель в радиусе r (или null). */
    static Object ownTurret(Player p, double r) {
        Location me = p.getLocation();
        Object best = null;
        double bd = r * r;
        for (Object t : all()) {
            if (!p.getUniqueId().equals(owner(t)) || !active(t)) continue;
            Location a = anchor(t);
            if (a == null || !me.getWorld().equals(a.getWorld())) continue;
            double d = a.distanceSquared(me);
            if (d < bd) { bd = d; best = t; }
        }
        return best;
    }

    /** Сколько своих турелей стоит в радиусе r. */
    static int ownCount(Player p, double r) {
        Location me = p.getLocation();
        int n = 0;
        for (Object t : all()) {
            if (!p.getUniqueId().equals(owner(t)) || !active(t)) continue;
            Location a = anchor(t);
            if (a != null && me.getWorld().equals(a.getWorld()) && a.distanceSquared(me) < r * r) n++;
        }
        return n;
    }

    /** По чему кликать, чтобы открыть панель: хитбокс турели (Interaction), иначе её стойка. */
    static Entity hitbox(Object t) {
        if (t == null) return null;
        try {
            Field f = t.getClass().getDeclaredField("hitbox");
            f.setAccessible(true);
            Object o = f.get(t);
            if (o instanceof Entity && ((Entity) o).isValid()) return (Entity) o;
        } catch (Throwable ignored) {}
        Object c = call(t, "core");
        return c instanceof Entity ? (Entity) c : null;
    }

    /** Открытая у игрока панель турели: её турель, иначе null. */
    static Object menuTurret(Player p) {
        InventoryHolder h = p.getOpenInventory().getTopInventory().getHolder();
        if (h == null || !h.getClass().getName().endsWith(".antiair.gui.TurretMenu")) return null;
        Object id = call(h, "turretId");
        return id == null ? null : call(manager(), "byId", id);
    }

    /** Открыть панель напрямую (если клик по хитбоксу не дошёл). */
    static void openMenu(Player p, Object t) {
        Object rt = runtime();
        if (rt == null || t == null) return;
        try {
            Class<?> menu = Class.forName("me.bibo.militarycraft.weapons.antiair.gui.TurretMenu", true, t.getClass().getClassLoader());
            for (Method m : menu.getMethods()) {
                if (m.getName().equals("open") && m.getParameterCount() == 3) { m.invoke(null, rt, p, t); return; }
            }
        } catch (Throwable ignored) {}
    }

    /**
     * Работа в открытой панели, как игрок: уголь из инвентаря в слот топлива (до 64, другой вид
     * топлива не мешаем) и кнопка режима «СВО». Возвращает, сколько угля положили, -1 - панели нет.
     */
    static int service(Player p) {
        InventoryHolder h = p.getOpenInventory().getTopInventory().getHolder();
        Object t = menuTurret(p);
        if (t == null) return -1;
        Object ftObj = call(t, "fuelType");
        Material ft = ftObj instanceof Material ? (Material) ftObj : null;
        int fc = fuelCount(t);
        if (ft == null || fc <= 0) { ft = null; fc = 0; }
        PlayerInventory inv = p.getInventory();
        int moved = 0;
        for (int i = 0; i < 36 && fc < MAX_FUEL; i++) {
            ItemStack it = inv.getItem(i);
            if (it == null || it.hasItemMeta() || !isCoal(it.getType())) continue;
            if (ft != null && it.getType() != ft) continue;
            int cap = Math.min(MAX_FUEL, it.getType().getMaxStackSize());
            int take = Math.min(it.getAmount(), cap - fc);
            if (take <= 0) continue;
            ft = it.getType();
            fc += take;
            moved += take;
            if (take >= it.getAmount()) inv.setItem(i, null);
            else it.setAmount(it.getAmount() - take);
        }
        if (moved > 0) call(t, "setFuel", ft, fc);
        if (!svoMode(t)) {
            try {
                Class<?> mode = Class.forName("me.bibo.militarycraft.weapons.antiair.turret.Mode", true, t.getClass().getClassLoader());
                call(t, "setMode", mode.getField("SVO").get(null));
            } catch (Throwable ignored) {}
        }
        call(h, "render", t);
        return moved;
    }
}
