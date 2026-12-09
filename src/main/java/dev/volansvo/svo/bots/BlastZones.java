package dev.volansvo.svo.bots;

import org.bukkit.Location;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Места, где скоро будет большой взрыв с известным радиусом: метеорная пушка (стрела
 * воткнулась, через 5 с там взрыв), метеор «Хаоса». Боты убегают за радиус заранее.
 */
public final class BlastZones {
    /** {центр, радиус, момент взрыва (мс)}. */
    public static final class Zone {
        public final Location at;
        public final double radius;
        public final long until;
        Zone(Location at, double radius, long until) { this.at = at; this.radius = radius; this.until = until; }
    }

    private static final List<Zone> ZONES = new CopyOnWriteArrayList<Zone>();

    private BlastZones() {}

    /** Взрыв через ms миллисекунд в точке at, поражает в радиусе radius. */
    public static void add(Location at, double radius, long ms) {
        if (at == null || at.getWorld() == null) return;
        long now = System.currentTimeMillis();
        ZONES.removeIf(z -> z.until < now - 1000);
        ZONES.add(new Zone(at.clone(), radius, now + ms));
    }

    public static List<Zone> active() {
        long now = System.currentTimeMillis();
        if (!ZONES.isEmpty()) ZONES.removeIf(z -> z.until < now - 500);
        return ZONES;
    }
}
