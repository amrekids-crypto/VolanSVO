package dev.volansvo.svo.bots;

import dev.volansvo.svo.bots.nav.Cell;
import dev.volansvo.svo.bots.nav.CostField;
import dev.volansvo.svo.bots.nav.NavGoal;
import dev.volansvo.svo.bots.nav.PathSearch;
import dev.volansvo.svo.bots.nav.PathStep;
import dev.volansvo.svo.bots.nms.BotNms;
import dev.volansvo.svo.bots.nms.NmsBlockView;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.WorldBorder;
import org.bukkit.block.Block;
import org.bukkit.entity.AbstractHorse;
import org.bukkit.entity.Ageable;
import org.bukkit.entity.Donkey;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Horse;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Mule;
import org.bukkit.entity.Pig;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.inventory.meta.Damageable;
import org.bukkit.util.BoundingBox;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.IntPredicate;

/**
 * Верховая езда: свиньи, лошади, ослы и мулы. Всё руками игрока: надеть седло, сесть ПКМ,
 * приручить (садиться, пока не перестанет сбрасывать), W и взгляд вместо руля, прыжок с
 * зарядкой, у свиньи удочка с морковью в руке и ПКМ ею для ускорения, присед - слезть.
 */
final class Mounts {

    private enum Mode { NONE, WALK, TAME, RIDE }

    private static final double REACH = 2.8;

    private final BotManager mgr;
    private final String name;
    private final Motor motor;
    private final IntPredicate hold;
    java.util.function.Consumer<String> log = m -> {};

    private Mode mode = Mode.NONE;
    private LivingEntity mount;
    private Location dest, forced;
    private int since, nextPlan, banUntil, tameUntil, lastClick, noDestSince;
    private final Map<UUID, Integer> bad = new HashMap<UUID, Integer>();
    // езда
    private float yaw;
    private int keepUntil, nextSteer, nextBoost, jumpedAt, stuck;
    private double jumpAt, clearAhead, best;
    private int bestTick, posTick;
    private Location pos;
    private double startDist;
    private int jumps, boosts;
    // маршрут: тот же поиск пути, что у пешего бота, но без работ и по проходам в ширину лошади
    private PathSearch search;
    private List<PathStep> path;
    private int pathIdx, searchAt, nextSearch, deadEnds, leftAt = -100;

    Mounts(BotManager mgr, String name, Motor motor, IntPredicate hold) {
        this.mgr = mgr;
        this.name = name;
        this.motor = motor;
        this.hold = hold;
    }

    boolean active() { return mode != Mode.NONE; }
    boolean riding() { return mode == Mode.RIDE; }

    String state() { return mode == Mode.NONE ? "" : " верхом=" + mode + (mount == null ? "" : "/" + mount.getType()) + (mode == Mode.RIDE ? " пр" + jumps + " уск" + boosts : ""); }

    Location walkTarget() { return mode == Mode.WALK && mount != null && mount.isValid() ? mount.getLocation() : null; }

    void walkFailed(int now) { giveUp(now, 20 * 90); }

    void reset(Player p) {
        if (p != null && mode == Mode.RIDE && p.isInsideVehicle()) dismount(p);
        mode = Mode.NONE;
        mount = null;
        forced = null;
    }

    /** Проверка с консоли: ехать верхом в точку, если рядом есть на ком. */
    void force(Location to) {
        forced = to;
        nextPlan = 0;
        banUntil = 0;
        bad.clear();
    }

    // =====================================================================  что есть

    private static boolean plain(ItemStack it, Material m) {
        return it != null && it.getType() == m && it.getPersistentDataContainer().isEmpty();
    }

    /** Обычная удочка с морковью (предметы EI и warkit на той же основе не в счёт). */
    static boolean isCarrot(ItemStack it) { return plain(it, Material.CARROT_ON_A_STICK); }
    static boolean isSaddle(ItemStack it) { return plain(it, Material.SADDLE); }

    static int slotOf(Player p, boolean saddle) {
        PlayerInventory inv = p.getInventory();
        for (int i = 0; i < 36; i++) if (saddle ? isSaddle(inv.getItem(i)) : isCarrot(inv.getItem(i))) return i;
        return -1;
    }

    private static int emptySlot(Player p) {
        PlayerInventory inv = p.getInventory();
        for (int i = 0; i < 36; i++) { ItemStack it = inv.getItem(i); if (it == null || it.getType().isAir()) return i; }
        return -1;
    }

    private static boolean kind(Entity e) {
        return e instanceof Pig || e instanceof Horse || e instanceof Donkey || e instanceof Mule;
    }

    private static boolean saddled(LivingEntity e) {
        if (e instanceof Pig) return ((Pig) e).hasSaddle();
        return e instanceof AbstractHorse && ((AbstractHorse) e).getInventory().getSaddle() != null;
    }

    private static boolean tamed(LivingEntity e) { return !(e instanceof AbstractHorse) || ((AbstractHorse) e).isTamed(); }

    /** Можем ли мы на нём поехать с тем, что есть в инвентаре. */
    private static boolean usable(Player p, LivingEntity e) {
        if (!e.isValid() || e.isDead() || !e.getPassengers().isEmpty() || e.isInsideVehicle()) return false;
        if (!((Ageable) e).isAdult() || e.getLocation().getBlock().isLiquid()) return false;
        if (e instanceof LivingEntity && e.isLeashed()) return false;
        if (e instanceof Pig && slotOf(p, false) < 0) return false;
        if (!saddled(e) && slotOf(p, true) < 0) return false;
        return tamed(e) || emptySlot(p) >= 0;
    }

    // =====================================================================  планирование

    /** Раз в секунду: далеко ли идти и есть ли рядом на ком поехать. */
    void plan(Player p, int now, Location travel, boolean danger) {
        if (forced != null) { travel = forced; danger = false; }
        if (mode == Mode.RIDE) {
            if (danger) { log.accept(name + " спешивается: опасность"); finish(p, now, 20 * 15); return; }
            if (travel != null && travel.getWorld().equals(p.getWorld())) {
                if (dest == null || flat(dest, travel) > 12) { best = Double.MAX_VALUE; bestTick = now; }
                dest = travel.clone();
                noDestSince = now;
            } else if (now - noDestSince > 60) finish(p, now, 20 * 10);
            return;
        }
        if (danger) { if (mode == Mode.WALK) mode = Mode.NONE; else if (mode == Mode.TAME) finish(p, now, 20 * 20); return; }
        if (mode != Mode.NONE) { if (travel != null) dest = travel.clone(); return; }
        if (now < nextPlan || now < banUntil || travel == null || !travel.getWorld().equals(p.getWorld())) return;
        nextPlan = now + 20;
        if (p.isInsideVehicle() || !BotNms.onGround(p) || BotNms.inWater(p)) return;
        Location me = p.getLocation();
        double far = flat(me, travel);
        if (far < 40) return;
        bad.values().removeIf(t -> t < now);
        LivingEntity pick = null;
        double bs = Double.MAX_VALUE;
        for (Entity e : p.getNearbyEntities(24, 6, 24)) {
            if (!kind(e) || bad.containsKey(e.getUniqueId()) || !usable(p, (LivingEntity) e)) continue;
            Location l = e.getLocation();
            if (edge(l) < 6) continue;
            double d = l.distance(me);
            if (d > far * 0.35) continue; // крюк ради лошади не окупится
            double s = d + (e instanceof Pig ? 6 : 0) + (saddled((LivingEntity) e) ? 0 : 3) + (tamed((LivingEntity) e) ? 0 : 14);
            if (s < bs) { bs = s; pick = (LivingEntity) e; }
        }
        if (pick == null) return;
        mount = pick;
        dest = travel.clone();
        mode = Mode.WALK;
        since = now;
        lastClick = 0;
        log.accept(name + " идёт к животному (" + pick.getType() + ") ехать верхом, путь " + (int) far + " бл.");
    }

    // =====================================================================  каждый тик

    /** true - бот садится или едет, остальное поведение в этот тик не нужно. */
    boolean tick(Player p, int now, LivingEntity enemy, boolean fleeingZone) {
        Entity v = p.getVehicle();
        if (mode == Mode.NONE) {
            if (v == null || !kind(v) || now - leftAt < 15) return false; // слезаем, это занимает пару тиков
            mount = (LivingEntity) v; // посадили без нас
            startRide(p, now);
        }
        if (mount == null || !mount.isValid() || mount.isDead()) { mode = Mode.NONE; mount = null; nextPlan = now + 40; motor.stop(p); return false; }
        boolean near = enemy != null && enemy.getWorld().equals(p.getWorld()) && enemy.getLocation().distanceSquared(p.getLocation()) < 35 * 35;
        if (near && !fleeingZone && forced == null) {
            if (mode == Mode.WALK) { mode = Mode.NONE; nextPlan = now + 100; return false; }
            if (v != null) { log.accept(name + " спешивается: враг рядом"); finish(p, now, 20 * 20); return true; }
        }
        switch (mode) {
            case WALK: return approach(p, now);
            case TAME: return tame(p, now);
            case RIDE: return ride(p, now);
            default: return false;
        }
    }

    private boolean approach(Player p, int now) {
        if (mount.equals(p.getVehicle())) { if (tamed(mount) || saddled(mount)) startRide(p, now); else { mode = Mode.TAME; } return true; }
        if (now - since > 20 * 25 || !usable(p, mount)) { giveUp(now, 20 * 60); return false; }
        Location me = p.getLocation(), at = mount.getLocation();
        if (me.distance(at) > REACH) return false; // идём, путь ведёт навигатор
        motor.stop(p);
        motor.turn(p, Motor.yawTo(at.getX() - me.getX(), at.getZ() - me.getZ()), 25f, 30f);
        boolean needSaddle = !saddled(mount) && tamed(mount);
        int slot = needSaddle ? slotOf(p, true) : emptySlot(p);
        // Пустая рука: дикая лошадь с предметом в руке не даёт сесть. Приручённой подойдёт любой.
        if (slot >= 0 && !hold.test(slot)) return true;
        if (now - lastClick < 10) return true;
        lastClick = now;
        BotNms.sneak(p, false);
        BotNms.interact(p, mount);
        if (needSaddle) log.accept(name + " надевает седло (" + mount.getType() + ")");
        return true;
    }

    /** Дикая лошадь: сидим, пока не приручится; сбросила - садимся снова. */
    private boolean tame(Player p, int now) {
        if (tameUntil == 0) { tameUntil = now + 20 * 60; log.accept(name + " приручает (" + mount.getType() + ")"); }
        if (now > tameUntil) { tameUntil = 0; finish(p, now, 20 * 60); return true; }
        motor.stop(p);
        if (mount.equals(p.getVehicle())) {
            if (!tamed(mount)) return true;
            // Приручили: слезаем, надеваем седло и садимся обратно.
            log.accept(name + " приручил (" + mount.getType() + ")");
            dismount(p);
        }
        tameUntil = tamed(mount) ? 0 : tameUntil;
        mode = Mode.WALK;
        since = now;
        lastClick = now + 4;
        return true;
    }

    private void startRide(Player p, int now) {
        mode = Mode.RIDE;
        since = bestTick = posTick = noDestSince = now;
        best = Double.MAX_VALUE;
        pos = null;
        stuck = jumps = boosts = 0;
        keepUntil = nextSteer = nextSearch = deadEnds = 0;
        search = null;
        path = null;
        nextBoost = now + 30;
        yaw = p.getLocation().getYaw();
        startDist = dest == null ? 0 : flat(p.getLocation(), dest);
        log.accept(name + " едет верхом (" + mount.getType() + ")" + (dest == null ? "" : " к " + dest.getBlockX() + "," + dest.getBlockZ() + ", " + (int) startDist + " бл."));
    }

    // =====================================================================  езда

    private boolean ride(Player p, int now) {
        if (!mount.equals(p.getVehicle())) { // сбросили или слезли
            boolean wild = !tamed(mount);
            mode = wild ? Mode.WALK : Mode.NONE;
            since = now;
            nextPlan = now + 60;
            motor.stop(p);
            return wild;
        }
        boolean pig = mount instanceof Pig;
        if (pig) { // без моркови в руке свинья не слушается
            int c = slotOf(p, false);
            if (c < 0) { log.accept(name + " морковь кончилась"); finish(p, now, 20 * 20); return true; }
            if (!hold.test(c)) return true;
        }
        if (dest == null) { motor.stop(p); return true; }
        Location me = mount.getLocation();
        if (BotNms.inWater(p) || me.getBlock().isLiquid()) { finish(p, now, 20 * 20); return true; }
        double d = flat(me, dest);
        if (d < 6) {
            log.accept(name + " доехал верхом: " + (int) startDist + " бл. за " + (now - since) / 20 + " с, прыжков " + jumps + ", ускорений " + boosts);
            forced = null;
            finish(p, now, 20 * 10);
            return true;
        }
        if (d < best - 3) { best = d; bestTick = now; }
        if (deadEnds >= 3 || now - bestTick > 20 * 10 || now - since > 20 * 25 + startDist * 8) { log.accept(name + " верхом не проехать, дальше пешком"); bad.put(mount.getUniqueId(), now + 20 * 60); forced = null; finish(p, now, 20 * 40); return true; }

        boolean ground = mount.isOnGround();
        if (now - posTick >= 25) {
            boolean still = pos != null && pos.getWorld().equals(me.getWorld()) && pos.distance(me) < 1.0;
            pos = me.clone();
            posTick = now;
            if (still && now - since > 40) { // упёрлись: уходим вбок, прыгаем
                stuck++;
                path = null;
                nextSearch = now + 25;
                yaw += stuck % 2 == 0 ? 110 : -110;
                keepUntil = now + 20;
                if (!pig && ground) jump(p, now, 100);
            }
        }
        route(me, now);
        if (now >= keepUntil && now >= nextSteer && ground) { if (!follow(me, now, pig)) steer(me, d, now, pig); nextSteer = now + 2; }
        motor.turn(p, yaw, 8f, 14f);
        // Пока голова не повернулась, не разгоняемся в стену.
        float off = Math.abs(Motor.wrap(yaw - p.getLocation().getYaw()));
        BotNms.input(p, off > 70 ? 0.15f : off > 35 ? 0.5f : 1f, 0f, false);
        if (!pig && jumpAt > 0 && ground && off < 15) {
            double speed = Math.hypot(mount.getVelocity().getX(), mount.getVelocity().getZ());
            jumpAt -= speed;
            if (jumpAt < 1.6 + speed * 3) { jump(p, now, 100); keepUntil = now + 14; jumpAt = -1; }
        }
        if (pig && now >= nextBoost && d > 20 && clearAhead > 7 && off < 15) boost(p, now);
        return true;
    }

    private void jump(Player p, int now, int power) {
        if (now - jumpedAt < 15) return;
        jumpedAt = now;
        jumps++;
        BotNms.horseJump(p, power);
    }

    /** ПКМ удочкой с морковью: свинья срывается вперёд, удочка изнашивается на 7. */
    private void boost(Player p, int now) {
        ItemStack it = p.getInventory().getItemInMainHand();
        nextBoost = now + 40;
        if (!isCarrot(it)) return;
        int was = ((Damageable) it.getItemMeta()).getDamage();
        if (was + 7 >= it.getType().getMaxDurability()) { nextBoost = now + 20 * 600; return; } // последнее ускорение сломает руль
        BotNms.useItem(p, false);
        ItemStack after = p.getInventory().getItemInMainHand();
        if (isCarrot(after) && ((Damageable) after.getItemMeta()).getDamage() > was) { boosts++; nextBoost = now + 100; }
    }

    /** Маршрут до цели (или до края поиска в её сторону), считается понемногу. */
    private void route(Location me, int now) {
        if (path != null && !path.isEmpty()) {
            PathStep last = path.get(path.size() - 1);
            if (pathIdx >= path.size() - 6 && Math.hypot(last.x - dest.getX(), last.z - dest.getZ()) > 6 && search == null) nextSearch = Math.min(nextSearch, now);
            else if (search == null) return;
        }
        if (search == null) {
            if (now < nextSearch || !mount.isOnGround()) return;
            final NmsBlockView view = new NmsBlockView(me.getWorld(), true, null, null);
            view.locked = Bot::isLocked;
            PathSearch.Options o = new PathSearch.Options();
            o.dig = false;
            o.parkourGap = mount instanceof AbstractHorse && jumpHeight((AbstractHorse) mount) > 1.3 ? 2 : 0; // ров лошадь берёт с ходу
            o.maxNodes = 5000;
            o.weight = 1.15;
            WorldBorder wb = me.getWorld().getWorldBorder();
            final double cx = wb.getCenter().getX(), cz = wb.getCenter().getZ(), half = wb.getSize() / 2.0;
            final boolean inside = edge(me) > 2;
            search = new PathSearch(view, (x, y, z) -> {
                if (inside && half - Math.max(Math.abs(x + 0.5 - cx), Math.abs(z + 0.5 - cz)) < 1.5) return CostField.BLOCKED;
                boolean w = !Cell.bodyFree(view.type(x - 1, y + 1, z)), e = !Cell.bodyFree(view.type(x + 1, y + 1, z));
                boolean n = !Cell.bodyFree(view.type(x, y + 1, z - 1)), s = !Cell.bodyFree(view.type(x, y + 1, z + 1));
                if (w && e || n && s || Cell.kind(view.type(x, y, z)) == Cell.DOOR) return CostField.BLOCKED; // лошадь не пролезет
                double c = (w || e ? 6 : 0) + (n || s ? 6 : 0);
                if (!Cell.bodyFree(view.type(x, y + 2, z))) c += 15; // всадник заденет головой
                if (Cell.kind(view.type(x, y, z)) == Cell.WATER) c += 60;
                return c;
            }, new NavGoal.Near(dest.getBlockX(), dest.getBlockY(), dest.getBlockZ(), 4), o, me.getBlockX(), (int) Math.floor(me.getY() + 0.2), me.getBlockZ());
            searchAt = now;
        }
        PathSearch.State st = search.step(System.nanoTime() + 400_000L);
        if (st == PathSearch.State.RUNNING && now - searchAt > 30) st = search.finishNow();
        if (st == PathSearch.State.RUNNING) return;
        List<PathStep> l = st == PathSearch.State.FAILED ? null : search.path();
        search = null;
        nextSearch = now + 60;
        // Дороги для лошади дальше нет: маршрут кончается не ближе к цели, чем мы сейчас.
        PathStep end = l == null ? null : l.get(l.size() - 1);
        double left = end == null ? 1e9 : Math.hypot(end.x - dest.getX(), end.z - dest.getZ());
        if (st != PathSearch.State.FOUND && left > flat(me, dest) - 6) deadEnds++;
        else { deadEnds = 0; if (l.size() > 3) { path = l; pathIdx = 0; } }
    }

    /** Держим курс на самый дальний узел маршрута, до которого можно доехать напрямик. */
    private boolean follow(Location me, int now, boolean pig) {
        if (path == null) return false;
        int n = pathIdx;
        double bd = Double.MAX_VALUE;
        for (int i = pathIdx; i < Math.min(path.size(), pathIdx + 14); i++) {
            PathStep s = path.get(i);
            double q = Math.hypot(s.x + 0.5 - me.getX(), s.z + 0.5 - me.getZ()) + Math.abs(s.y - me.getY()) * 0.5;
            if (q <= bd) { bd = q; n = i; }
        }
        if (bd > 6) { path = null; nextSearch = now; return false; } // унесло с маршрута
        if (n > pathIdx) { pathIdx = n; bestTick = now; }
        if (pathIdx >= path.size() - 1) { path = null; nextSearch = now; return false; }
        for (int i = Math.min(path.size() - 1, pathIdx + 12); i > pathIdx; i -= i > pathIdx + 4 ? 2 : 1) {
            PathStep s = path.get(i);
            double dx = s.x + 0.5 - me.getX(), dz = s.z + 0.5 - me.getZ(), len = Math.hypot(dx, dz);
            float to = Motor.yawTo(dx, dz);
            if (i > pathIdx + 2 && len > 1.5) {
                double[] c = probe(me, to, len, pig);
                if (c[0] < len - 0.7) continue;
                clearAhead = c[0];
                jumpAt = c[1];
            } else {
                clearAhead = len;
                jumpAt = -1;
                if (s.move == PathStep.PARKOUR) jumpAt = Math.max(0.1, len - 2);
            }
            yaw = to;
            return true;
        }
        return false;
    }

    /** Курс: прямо к цели, а если там стена, вода или обрыв, ближайший свободный. */
    private void steer(Location me, double d, int now, boolean pig) {
        float to = Motor.yawTo(dest.getX() - me.getX(), dest.getZ() - me.getZ());
        double look = Math.min(14, d), bestScore = -1e9;
        float pick = to;
        for (int off : new int[]{0, 15, -15, 30, -30, 50, -50, 75, -75, 100, -100, 135, -135, 180}) {
            double[] c = probe(me, to + off, look, pig);
            double turn = Math.abs(Motor.wrap(to + off - yaw)) / 180.0;
            double s = c[0] - Math.abs(off) / 180.0 * 9 - turn * 4 - (c[1] > 0 ? 1.5 : 0);
            if (s > bestScore) { bestScore = s; pick = to + off; clearAhead = c[0]; jumpAt = c[1]; }
            if (off == 0 && c[0] >= look - 0.1 && c[1] < 0) break;
        }
        // Обходим препятствие: держим курс дольше, иначе животное качается туда-сюда у стены.
        if (Math.abs(Motor.wrap(pick - to)) > 40) keepUntil = now + (int) Math.min(20, clearAhead * 2);
        yaw = Motor.wrap(pick);
    }

    /** {сколько блоков свободно по курсу, где прыгать (или -1)}. */
    private double[] probe(Location me, float yaw, double max, boolean pig) {
        World w = me.getWorld();
        double r = Math.toRadians(yaw), fx = -Math.sin(r), fz = Math.cos(r);
        double y = me.getY(), jumpAt = -1, tall = pig ? 2.3 : 2.9;
        double rise = pig ? 0 : jumpHeight((AbstractHorse) mount) - 0.08;
        double startEdge = edge(me);
        for (double s = 0.6; s <= max; s += 0.6) {
            double x = me.getX() + fx * s, z = me.getZ() + fz * s;
            double e = edge(new Location(w, x, y, z));
            if (e < 1.5 && e < startEdge) return new double[]{s - 0.6, jumpAt};
            double g = surface(w, x, z, y, 1.05, tall);
            for (double side = -0.65; side < 0.7 && g != WALL && g != BAD; side += 1.3) {
                double o = surface(w, x - fz * side, z + fx * side, y, 1.05, tall);
                if (o == WALL || o == BAD) g = o;
            }
            if (g == BAD) return new double[]{s - 0.6, jumpAt};
            if (g == WALL) {
                if (jumpAt > 0 || rise < 1.2 || s < 1.0) return new double[]{s - 0.6, jumpAt};
                g = surface(w, x, z, y, rise, tall);
                if (g == WALL || g == BAD || g == HOLE) return new double[]{s - 0.6, jumpAt};
                for (double side = -0.65; side < 0.7; side += 1.3) {
                    double o = surface(w, x - fz * side, z + fx * side, y, rise, tall);
                    if (o == WALL || o == BAD) return new double[]{s - 0.6, jumpAt};
                }
                jumpAt = s;
            } else if (g == HOLE) {
                // Яма или канава: лошадь перепрыгнет, если за ней (до 4 блоков) есть земля.
                double land = -1;
                if (rise >= 1.2 && jumpAt < 0) {
                    for (double k = s + 0.6; k <= s + 3.7; k += 0.6) {
                        double o = surface(w, me.getX() + fx * k, me.getZ() + fz * k, y, 1.05, tall);
                        if (o == WALL || o == BAD) break;
                        if (o != HOLE && o > y - 1.5) { land = k; g = o; break; }
                    }
                }
                if (land < 0) return new double[]{s - 0.6, jumpAt};
                jumpAt = s;
                s = land;
            }
            y = g;
        }
        return new double[]{max, jumpAt};
    }

    private static final double WALL = 1e6, BAD = 1e7, HOLE = -1e6;

    /** Высота опоры в столбце, если туда можно попасть с высоты y, поднявшись не выше rise. */
    private static double surface(World w, double x, double z, double y, double rise, double tall) {
        int bx = (int) Math.floor(x), bz = (int) Math.floor(z);
        if (!w.isChunkLoaded(bx >> 4, bz >> 4)) return BAD;
        double g = HOLE;
        for (int by = (int) Math.floor(y + rise); by >= (int) Math.floor(y - 4); by--) {
            Block b = w.getBlockAt(bx, by, bz);
            if (danger(b)) return BAD;
            double t = top(b);
            if (t > 0) { g = by + t; break; }
        }
        if (g == HOLE) return HOLE;
        if (g > y + rise) return WALL;
        for (int by = (int) Math.floor(g + 0.01); by < g + tall; by++) {
            Block b = w.getBlockAt(bx, by, bz);
            if (danger(b)) return BAD;
            if (by + top(b) > g + 0.01 && top(b) > 0) return WALL;
        }
        return g;
    }

    private static double top(Block b) {
        if (b.isPassable()) return 0;
        double t = 0;
        for (BoundingBox bb : b.getCollisionShape().getBoundingBoxes()) t = Math.max(t, bb.getMaxY());
        return t;
    }

    private static boolean danger(Block b) {
        if (b.isLiquid()) return true;
        switch (b.getType()) {
            case FIRE: case SOUL_FIRE: case CACTUS: case MAGMA_BLOCK: case CAMPFIRE: case SOUL_CAMPFIRE:
            case POWDER_SNOW: case SWEET_BERRY_BUSH: case COBWEB: case WITHER_ROSE: case KELP: case KELP_PLANT:
            case SEAGRASS: case TALL_SEAGRASS: case BUBBLE_COLUMN:
                return true;
            default:
                return false;
        }
    }

    /** Высота прыжка в блоках по силе прыжка животного (кривая из вики). */
    static double jumpHeight(AbstractHorse h) {
        double j = h.getJumpStrength();
        return Math.max(0, -0.1817584952 * j * j * j + 3.689713992 * j * j + 2.128599134 * j - 0.343930367);
    }

    // =====================================================================  мелочи

    private void giveUp(int now, int ban) {
        if (mount != null) bad.put(mount.getUniqueId(), now + ban);
        mode = Mode.NONE;
        mount = null;
        nextPlan = now + 60;
    }

    private void finish(Player p, int now, int ban) {
        leftAt = now;
        motor.stop(p);
        if (p.isInsideVehicle()) dismount(p);
        mode = Mode.NONE;
        mount = null;
        banUntil = now + ban;
    }

    private void dismount(Player p) {
        BotNms.input(p, 0f, 0f, false);
        BotNms.keys(p, false, false, false, false, false, true);
        final Entity from = p.getVehicle();
        Bukkit.getScheduler().runTaskLater(Bukkit.getPluginManager().getPlugin("VolanSVO"), () -> {
            if (!p.isOnline()) return;
            BotNms.keys(p, false, false, false, false, false, false);
            if (from != null && from.equals(p.getVehicle())) p.leaveVehicle();
        }, 3L);
    }

    private static double edge(Location l) {
        WorldBorder wb = l.getWorld().getWorldBorder();
        return wb.getSize() / 2.0 - Math.max(Math.abs(l.getX() - wb.getCenter().getX()), Math.abs(l.getZ() - wb.getCenter().getZ()));
    }

    private static double flat(Location a, Location b) { return Math.hypot(a.getX() - b.getX(), a.getZ() - b.getZ()); }
}
