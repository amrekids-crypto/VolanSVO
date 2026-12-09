package dev.volansvo.svo.bots;

import org.bukkit.Location;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.RegisteredListener;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

/**
 * Снаряжение MilitaryCraft (модуль warkit), которым бот пользуется сам по ситуации:
 * ремкомплект, камуфляж, сканер, маркер, стенка-бойница, колючка, C4, пулемёт «Максим».
 * Состояние модуля (пулемёты, заряды, маскировка) читается рефлексией: WarKitRuntime берём у
 * зарегистрированного DeployableListener (его поле plugin).
 *
 * Как работают предметы (всё по ПКМ):
 * - repair_kit: 4 с стоять на месте, чинит броню (и технику, в которой сидишь);
 * - camo_cloak: маскировка под ближайший блок с невидимостью, любое движение её снимает;
 * - recon_scanner: 60 с показывает расстояние до ближайшего игрока;
 * - marker: ударить им врага - 5 минут видно, где он;
 * - firing_wall: по блоку земли, стенка 3x3 вплотную перед игроком (по ближайшей стороне
 *   света), посередине на уровне глаз бойница;
 * - barbed_wire: по блоку земли, полоса колючки поперёк взгляда, держит и ранит;
 * - c4: по поверхности; подрыв - присесть и дважды прыгнуть за 1,5 с;
 * - maxim: по блоку земли, сектор ±70° по взгляду; ПКМ по нему - сесть, любой клик - очередь,
 *   присед - встать. Перегревается после ~80 выстрелов.
 */
final class WarKit {

    private WarKit() {}

    static final Set<String> IDS = new HashSet<String>(Arrays.asList(
        "repair_kit", "camo_cloak", "recon_scanner", "marker", "firing_wall", "barbed_wire", "c4", "maxim"));

    /** id предмета из списка выше или null. */
    static String id(ItemStack it) {
        String w = Items.warkitId(it);
        return w != null && IDS.contains(w) ? w : null;
    }

    static int slot(Player p, String id) {
        for (int i = 0; i < 36; i++) if (id.equals(id(p.getInventory().getItem(i)))) return i;
        return -1;
    }

    static double value(String id) {
        switch (id) {
            case "maxim": return 20;
            case "firing_wall": case "c4": return 14;
            case "camo_cloak": return 13;
            case "barbed_wire": return 12;
            case "recon_scanner": return 11;
            case "repair_kit": return 10;
            default: return 9;
        }
    }

    // ================================================================== рефлексия

    private static Object runtime;
    private static long runtimeAt;

    private static Object runtime() {
        long t = System.currentTimeMillis();
        if (runtime != null && t - runtimeAt < 60_000) return runtime;
        runtime = null;
        runtimeAt = t;
        try {
            for (RegisteredListener rl : PlayerInteractEntityEvent.getHandlerList().getRegisteredListeners()) {
                Listener l = rl.getListener();
                if (!l.getClass().getName().endsWith(".warkit.weapon.DeployableListener")) continue;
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

    private static Object field(Object o, String name) {
        if (o == null) return null;
        try {
            Field f = o.getClass().getDeclaredField(name);
            f.setAccessible(true);
            return f.get(o);
        } catch (Throwable e) {
            return null;
        }
    }

    /** Замаскирован ли игрок камуфляжем. */
    static boolean disguised(Player p) {
        return Boolean.TRUE.equals(call(call(runtime(), "camo"), "isDisguised", p));
    }

    /** Есть ли у игрока заложенный C4. */
    static boolean hasCharge(UUID id) {
        return Boolean.TRUE.equals(call(call(runtime(), "explosives"), "hasCharge", id));
    }

    /** Сидит ли игрок за пулемётом. */
    static boolean manning(Player p) {
        return Boolean.TRUE.equals(call(call(runtime(), "deployables"), "isManning", p));
    }

    private static Collection<?> maxims() {
        Object m = field(call(runtime(), "deployables"), "maxims");
        return m instanceof Collection ? (Collection<?>) m : Collections.emptyList();
    }

    /** Свой пулемёт в радиусе r (объект Maxim) или null. */
    static Object ownMaxim(Player p, double r) {
        Location me = p.getLocation();
        Object best = null;
        double bd = r * r;
        for (Object m : maxims()) {
            if (!p.getUniqueId().equals(field(m, "owner"))) continue;
            Object l = field(m, "loc");
            if (!(l instanceof Location) || !((Location) l).getWorld().equals(me.getWorld())) continue;
            double d = ((Location) l).distanceSquared(me);
            if (d < bd) { bd = d; best = m; }
        }
        return best;
    }

    static Location maximLoc(Object m) {
        Object l = field(m, "loc");
        return l instanceof Location ? (Location) l : null;
    }

    static Entity maximHitbox(Object m) {
        Object h = field(m, "hitbox");
        return h instanceof Entity ? (Entity) h : null;
    }

    /** Направление ствола по умолчанию (yaw), вокруг него сектор ±70°. */
    static float maximYaw(Object m) {
        Object y = field(m, "forwardYaw");
        return y instanceof Float ? (Float) y : 0f;
    }

    static boolean overheated(Object m) {
        return Boolean.TRUE.equals(field(m, "overheated"));
    }

    static UUID mannedBy(Object m) {
        Object u = field(m, "mannedBy");
        return u instanceof UUID ? (UUID) u : null;
    }
}
