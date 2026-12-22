package dev.volansvo.svo.bots;

import dev.volansvo.svo.VolanSVO;
import dev.volansvo.svo.bots.nms.BotNms;
import org.bukkit.Location;
import org.bukkit.entity.Display;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.scheduler.BukkitRunnable;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Сторож ПВО MilitaryCraft. Сама турель это невидимая стойка, а модель состоит из отдельных
 * BlockDisplay. Если их убрала команда, чужой плагин или они не доехали до клиента, турель
 * продолжает стрелять невидимой: MilitaryCraft проверяет только стойку. Раз в секунду сверяем
 * модель, пропавшую собираем заново, а игроку, который её не получил, показываем ещё раз.
 */
final class TurretGuard extends BukkitRunnable {

    private static final double SHOW = 48;

    private final VolanSVO plugin;
    /** Турель+зритель -> сколько проверок подряд модель до него не доехала. */
    private final Map<String, Integer> unseen = new HashMap<String, Integer>();
    private final Map<UUID, Long> notedAt = new HashMap<UUID, Long>();
    private boolean broken;

    TurretGuard(VolanSVO plugin) {
        this.plugin = plugin;
        runTaskTimer(plugin, 40L, 20L);
    }

    @Override public void run() {
        if (broken) return;
        if (unseen.size() > 500) unseen.clear();
        if (notedAt.size() > 200) notedAt.clear();
        for (Object t : PvoKit.turrets()) {
            try {
                check(t);
            } catch (ReflectiveOperationException e) {
                broken = true;
                plugin.getLogger().warning("[ПВО] сторож модели отключён, другая версия MilitaryCraft: " + e);
                return;
            } catch (Throwable e) {
                note(t, "сторож модели: " + e);
            }
        }
    }

    private static Field field(Object o, String name) throws ReflectiveOperationException {
        Field f = o.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f;
    }

    private static Method method(Object o, String name, Class<?>... args) throws ReflectiveOperationException {
        Method m = o.getClass().getDeclaredMethod(name, args);
        m.setAccessible(true);
        return m;
    }

    @SuppressWarnings("unchecked")
    private void check(Object t) throws ReflectiveOperationException {
        if (!PvoKit.active(t)) return;
        Location at = PvoKit.anchor(t);
        if (at == null || at.getWorld() == null || !at.getWorld().isChunkLoaded(at.getBlockX() >> 4, at.getBlockZ() >> 4)) return;
        List<Display> parts = (List<Display>) field(t, "displays").get(t);
        List<Object> defs = (List<Object>) field(t, "partDefs").get(t);
        int gone = 0;
        for (Display d : parts) if (d == null || !d.isValid()) gone++;
        if (parts.isEmpty() || gone > 0) {
            int had = parts.size();
            for (Display d : parts) if (d != null) d.remove();
            parts.clear();
            defs.clear();
            method(t, "buildDisplays", Location.class).invoke(t, at.clone());
            method(t, "forceRefresh").invoke(t);
            note(t, "модель пропала (" + (had == 0 ? "вся" : gone + " из " + had) + "), собрал заново");
            return;
        }
        Field hf = field(t, "hitbox");
        Entity hitbox = (Entity) hf.get(t);
        if (hitbox == null || !hitbox.isValid()) {
            method(t, "buildHitbox", Location.class).invoke(t, at.clone());
            note(t, "хитбокс пропал, поставил заново");
        }
        for (Player v : at.getWorld().getPlayers()) {
            if (BotNms.isBot(v)) continue;
            String key = PvoKit.id(t) + "|" + v.getUniqueId();
            if (v.isDead() || v.getLocation().distanceSquared(at) > SHOW * SHOW) { unseen.remove(key); continue; }
            int missing = 0;
            for (Display d : parts) {
                Set<Player> seen = d.getTrackedBy();
                if (!seen.contains(v)) missing++;
            }
            if (missing == 0) { unseen.remove(key); continue; }
            int n = unseen.merge(key, 1, Integer::sum);
            if (n != 3 && n != 10 && n != 30) continue; // первые секунды сервер сам рассылает; трёх попыток хватит
            boolean hidden = false;
            for (Display d : parts) {
                if (d.getTrackedBy().contains(v)) continue;
                hidden |= !v.canSee(d);
                v.hideEntity(plugin, d);
                v.showEntity(plugin, d);
            }
            note(t, "игрок " + v.getName() + " не видел " + missing + " из " + parts.size() + " частей"
                + (hidden ? " (скрыты чужим плагином)" : "") + ", показал ещё раз");
        }
    }

    private void note(Object t, String what) {
        UUID id = PvoKit.id(t);
        long now = System.currentTimeMillis();
        Long last = id == null ? null : notedAt.get(id);
        if (last != null && now - last < 10_000) return;
        if (id != null) notedAt.put(id, now);
        Location a = PvoKit.anchor(t);
        plugin.getLogger().warning("[ПВО] турель у " + (a == null ? "?" : a.getWorld().getName() + " " + a.getBlockX() + "," + a.getBlockY()
            + "," + a.getBlockZ()) + ": " + what);
    }
}
