package dev.volansvo.svo.managers;

import org.bukkit.Bukkit;
import org.bukkit.FluidCollisionMode;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Particle;
import org.bukkit.World;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Entity;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.entity.ShulkerBullet;
import org.bukkit.entity.Warden;
import org.bukkit.scheduler.BukkitRunnable;
import org.bukkit.scoreboard.Objective;
import org.bukkit.util.RayTraceResult;
import org.bukkit.util.Vector;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.UUID;

/**
 * Полёт ракеты из «Ракетницы» (EI rockets / rocketspoly). Предмет только выпускает пулю
 * шалкера с тегом rocket_игрок_время и вызывает /asvorocket, дальше ведём её здесь
 * (цикл SCore на 400 тиков был тяжёлым, а ракета летела 3 бл/с и ставила динамит с
 * запалом 4 с, от которого все успевали уйти):
 *  - цель: враг, в которого целишься (конус 20°, до 90 блоков), иначе ближайший в 60;
 *  - разгон 0.7 -> 1.3 бл/тик, поворот не больше 8°/тик: от неё можно увернуться рывком в
 *    сторону вблизи или за укрытием, но не просто убежать;
 *  - взрыв сразу: в 1.8 блока от цели, о стену или землю, по любому врагу на пути;
 *  - сбить её ударом по-прежнему можно (пуля пропала далеко от цели - тихо гаснет).
 */
public final class RocketDriver extends BukkitRunnable implements CommandExecutor {

    private static final int LIFE = 20 * 12;
    private static final double V0 = 0.7, VMAX = 1.3, ACC = 0.05;
    private static final double TURN = Math.toRadians(8);
    private static final float POWER = 3.2f;

    private static final class Rocket {
        final String owner;
        final UUID bullet;
        final boolean team;
        UUID target;
        Location pos;
        Vector dir;
        double v = V0;
        int age;
        Rocket(String owner, UUID bullet, boolean team) { this.owner = owner; this.bullet = bullet; this.team = team; }
    }

    private final List<Rocket> rockets = new ArrayList<Rocket>();

    @Override
    public boolean onCommand(CommandSender s, Command c, String label, String[] a) {
        if (s instanceof Player && !s.isOp()) return true; // вызывает предмет от консоли
        if (a.length < 2) return true;
        Player owner = Bukkit.getPlayerExact(a[0]);
        if (owner == null) return true;
        ShulkerBullet b = null;
        for (Entity e : owner.getNearbyEntities(4, 4, 4)) {
            if (e instanceof ShulkerBullet && e.getScoreboardTags().contains(a[1])) { b = (ShulkerBullet) e; break; }
        }
        if (b == null) return true;
        Rocket r = new Rocket(owner.getName(), b.getUniqueId(), a.length < 3 || !"all".equalsIgnoreCase(a[2]));
        Location eye = owner.getEyeLocation();
        r.dir = eye.getDirection().normalize();
        r.pos = eye.clone().add(r.dir.clone().multiply(1.2));
        b.setGravity(false);
        b.setTarget(null);
        b.teleport(r.pos);
        LivingEntity t = pick(owner, r.team);
        if (t != null) r.target = t.getUniqueId();
        rockets.add(r);
        return true;
    }

    @Override
    public void run() {
        for (Iterator<Rocket> it = rockets.iterator(); it.hasNext(); ) {
            Rocket r = it.next();
            boolean alive;
            try { alive = tick(r); } catch (Throwable t) { alive = false; remove(r); }
            if (!alive) it.remove();
        }
    }

    private boolean tick(Rocket r) {
        Entity be = Bukkit.getEntity(r.bullet);
        World w = r.pos.getWorld();
        LivingEntity t = target(r);
        if (be == null || !be.isValid()) {
            // Пулю сбили ударом или она сама во что-то врезалась: у цели - взрыв, иначе гаснет.
            if (t != null && aim(t).distance(r.pos) < 2.6) boom(r, r.pos);
            else w.spawnParticle(Particle.LARGE_SMOKE, r.pos, 6, 0.2, 0.2, 0.2, 0.02);
            return false;
        }
        if (++r.age > LIFE) { boom(r, r.pos); return false; }
        r.v = Math.min(VMAX, r.v + ACC);
        if (t != null) {
            Vector want = aim(t).toVector().subtract(r.pos.toVector());
            if (want.lengthSquared() > 1e-6) r.dir = turn(r.dir, want.normalize(), TURN);
        }
        // Стена или земля на пути - взрыв в точке удара.
        RayTraceResult hit = w.rayTraceBlocks(r.pos, r.dir, r.v, FluidCollisionMode.NEVER, true);
        if (hit != null) {
            boom(r, hit.getHitPosition().toLocation(w).subtract(r.dir.clone().multiply(0.3)));
            return false;
        }
        Location next = r.pos.clone().add(r.dir.clone().multiply(r.v));
        // Цель или любой враг рядом с отрезком полёта - взрыв.
        for (Entity e : w.getNearbyEntities(next, r.v + 2, r.v + 2, r.v + 2)) {
            if (!(e instanceof Player) && !(e instanceof Warden) && (t == null || !e.getUniqueId().equals(t.getUniqueId()))) continue;
            if (!enemy(r, e) || e instanceof Player && ((Player) e).getGameMode() == GameMode.SPECTATOR) continue;
            double need = t != null && e.getUniqueId().equals(t.getUniqueId()) ? 1.8 : 1.2;
            if (segDist(r.pos, next, aim((LivingEntity) e)) < need) { boom(r, next); return false; }
        }
        r.pos = next;
        be.setVelocity(new Vector());
        be.teleport(next.clone().setDirection(r.dir));
        w.spawnParticle(Particle.SMOKE, next, 2, 0.05, 0.05, 0.05, 0.01);
        w.spawnParticle(Particle.FLAME, next, 1, 0.02, 0.02, 0.02, 0.0);
        return true;
    }

    private void boom(Rocket r, Location at) {
        remove(r);
        Player owner = Bukkit.getPlayerExact(r.owner);
        at.getWorld().createExplosion(at, POWER, false, true, owner);
    }

    private static void remove(Rocket r) {
        Entity be = Bukkit.getEntity(r.bullet);
        if (be != null) be.remove();
    }

    /** Цель ракеты: живая и всё ещё врагом (ЭМИ с тегом shsender сбивает наведение). */
    private LivingEntity target(Rocket r) {
        if (r.target == null) return null;
        Entity e = Bukkit.getEntity(r.target);
        if (!(e instanceof LivingEntity) || e.isDead() || !e.getWorld().equals(r.pos.getWorld())
                || e.getScoreboardTags().contains("shsender")
                || e instanceof Player && ((Player) e).getGameMode() != GameMode.SURVIVAL && ((Player) e).getGameMode() != GameMode.ADVENTURE
                || e.getLocation().distanceSquared(r.pos) > 150 * 150) {
            r.target = null;
            return null;
        }
        return (LivingEntity) e;
    }

    /** Кого выбрать: в прицеле (конус 20°, до 90 бл), иначе ближайший враг или варден в 60 бл. */
    private LivingEntity pick(Player owner, boolean team) {
        Location eye = owner.getEyeLocation();
        Vector look = eye.getDirection();
        LivingEntity aimed = null, near = null;
        double ba = Math.toRadians(20), bn = 60 * 60;
        Rocket probe = new Rocket(owner.getName(), null, team);
        for (Entity e : owner.getWorld().getNearbyEntities(eye, 90, 60, 90)) {
            if (!(e instanceof Player) && !(e instanceof Warden)) continue;
            if (!enemy(probe, e) || e.getScoreboardTags().contains("shsender")) continue;
            if (e instanceof Player && ((Player) e).getGameMode() != GameMode.SURVIVAL && ((Player) e).getGameMode() != GameMode.ADVENTURE) continue;
            Vector to = aim((LivingEntity) e).toVector().subtract(eye.toVector());
            double d2 = to.lengthSquared();
            if (d2 < 1e-6) continue;
            double ang = look.angle(to);
            if (ang < ba && d2 < 90 * 90) { ba = ang; aimed = (LivingEntity) e; }
            if (d2 < bn) { bn = d2; near = (LivingEntity) e; }
        }
        return aimed != null ? aimed : near;
    }

    private static boolean enemy(Rocket r, Entity e) {
        if (e instanceof Player) {
            Player p = (Player) e;
            if (p.getName().equals(r.owner)) return false;
            if (r.team) {
                int a = team(p), b = team(Bukkit.getPlayerExact(r.owner));
                if (a > 0 && a == b) return false;
            }
            return true;
        }
        return e instanceof LivingEntity;
    }

    private static int team(Player p) {
        if (p == null) return 0;
        Objective o = Bukkit.getScoreboardManager().getMainScoreboard().getObjective("svoteam");
        if (o == null) return 0;
        org.bukkit.scoreboard.Score s = o.getScoreFor(p);
        return s.isScoreSet() ? s.getScore() : 0;
    }

    private static Location aim(LivingEntity e) {
        return e.getLocation().add(0, e.getHeight() * 0.55, 0);
    }

    private static Vector turn(Vector from, Vector to, double max) {
        double ang = from.angle(to);
        if (Double.isNaN(ang) || ang <= max) return to.clone();
        Vector axis = from.getCrossProduct(to);
        if (axis.lengthSquared() < 1e-9) return from.clone();
        return from.clone().rotateAroundAxis(axis.normalize(), max).normalize();
    }

    private static double segDist(Location a, Location b, Location p) {
        Vector ab = b.toVector().subtract(a.toVector()), ap = p.toVector().subtract(a.toVector());
        double l2 = ab.lengthSquared();
        double k = l2 < 1e-9 ? 0 : Math.max(0, Math.min(1, ap.dot(ab) / l2));
        return ap.subtract(ab.multiply(k)).length();
    }

    /** Выключение плагина: ракеты не оставляем висеть. */
    public void shutdown() {
        for (Rocket r : rockets) remove(r);
        rockets.clear();
    }
}
