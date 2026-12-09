package dev.volansvo.svo.bots;

import dev.volansvo.svo.bots.nms.BotNms;
import org.bukkit.Bukkit;
import org.bukkit.FluidCollisionMode;
import org.bukkit.Location;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Interaction;
import org.bukkit.entity.Player;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.inventory.ItemStack;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.plugin.RegisteredListener;
import org.bukkit.util.RayTraceResult;
import org.bukkit.util.Vector;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.*;
import java.util.function.IntPredicate;

/**
 * Авиация и артиллерия MilitaryCraft в руках бота: БПЛА-камикадзе, Су-30, дирижабль и
 * установка «Белочка». Всё делается действиями игрока: ПКМ предметом по блоку (поставить),
 * ПКМ по хитбоксу (сесть), взгляд (руль), W/S/пробел, ЛКМ/ПКМ (оружие), присед (выйти),
 * для артиллерии ПКМ по установке и команда /shoot x z.
 *
 * Управление машинами (из config.yml MilitaryCraft и классов плагина):
 *  - БПЛА: после посадки летит сам со скоростью 1.7 бл/тик, курс и высота за взглядом
 *    (до 16°/тик). ПКМ ракета (4 шт), ЛКМ подрыв, двойной присед выход. Тело пилота
 *    остаётся стойкой на месте взлёта, после подрыва пилот возвращается к ней.
 *  - Су-30: W газ (до 1.6 бл/тик), пробел форсаж (греется), нос за взглядом 6°/тик,
 *    ЛКМ ракеты по носу (12, по одной в 2 с), ПКМ бомба. Медленнее 1.25 бл/тик в воздухе
 *    проседает, о землю быстрее 0.65 разбивается. Присед катапульта (медленное падение 6 с).
 *  - Дирижабль: как вертолёт, только медленный: 0.36 бл/тик, поворот 1.6°/тик, взгляд
 *    вверх/вниз набор/снижение, пробел подъём. ЛКМ и ПКМ бомба (12). Хрупкий.
 *  - Артиллерия: ПКМ по блоку установки включает прицельную камеру (игрок становится
 *    наблюдателем), /shoot x z пускает залп из трёх снарядов, /artillery exit возвращает.
 *    3 залпа на установку, остывание 2 минуты.
 */
final class AirOps {

    static final String JET = "jet", SHIP = "airship", UAV = "uav", ARTY = "arty";

    private enum Mode { NONE, SITE, PLACE, WALK, FLY, ARTY_PLACE, ARTY_WALK, ARTY_AIM }

    private final BotManager mgr;
    private final VolanHooks hooks;
    private final UUID self;
    private final String name;
    private final Motor motor;
    private final IntPredicate hold;
    private final Random rnd = new Random();

    /** Ближайший известный враг в радиусе (видел, слышал, сказали). */
    java.util.function.Function<Double, Player> knownEnemy = r -> null;
    /** Куда бить артиллерией: место врага, о котором бот знает (не у своих), или null. */
    java.util.function.Function<Location, Location> artyTarget = l -> null;
    /** Заметки бота. */
    java.util.function.Consumer<String> log = m -> {};
    /** Тиммейт рядом с точкой (радиус). */
    java.util.function.BiPredicate<Location, Double> allyNear = (l, r) -> false;
    /** Насколько бот любит технику (0..1). */
    double vehicleLove = 0.25;

    private Mode mode = Mode.NONE;
    private String kind;
    private String vehId;
    private Entity hitbox;
    private int since, nextPlan, slot = -1;
    private final Map<String, Integer> banUntil = new HashMap<String, Integer>();
    private final Set<UUID> known = new HashSet<UUID>();
    private float placeYaw;
    private int artySeenAt = -1;
    /** Площадка, к которой идём ставить машину, и направление полосы. */
    private Location site;
    private Vector siteDir;
    private final java.util.List<Location> badSites = new java.util.ArrayList<Location>();

    AirOps(BotManager mgr, VolanHooks hooks, UUID self, String name, Motor motor, IntPredicate hold) {
        this.mgr = mgr;
        this.hooks = hooks;
        this.self = self;
        this.name = name;
        this.motor = motor;
        this.hold = hold;
    }

    boolean active() { return mode != Mode.NONE; }

    /** Сидим в машине (или в прицеле артиллерии): мозг пешехода не нужен. */
    boolean flying() { return mode == Mode.FLY || mode == Mode.ARTY_AIM; }

    String state() { return mode == Mode.NONE ? "" : " air=" + mode + "/" + kind; }

    /** Куда идти пешком (к машине или к установке), или null. */
    Location walkTarget() {
        if (mode == Mode.WALK && hitbox != null && hitbox.isValid()) {
            // Хитбокс бывает высоко (корпус дирижабля): идём на землю под ним.
            Location hl = hitbox.getLocation();
            World w = hl.getWorld();
            for (int y = hl.getBlockY(); y > hl.getBlockY() - 12; y--) {
                if (w.getBlockAt(hl.getBlockX(), y - 1, hl.getBlockZ()).getType().isSolid()
                        && w.getBlockAt(hl.getBlockX(), y, hl.getBlockZ()).isPassable()) {
                    return new Location(w, hl.getX(), y, hl.getZ());
                }
            }
            return hl;
        }
        if (mode == Mode.SITE && site != null) return site;
        if (mode == Mode.ARTY_WALK && arty != null) return Arty.block(arty).add(0.5, 0, 0.5);
        return null;
    }

    void walkFailed(Player p, int now) {
        // До площадки не дойти (обрыв, вода, стена): пробуем другую, до трёх раз.
        if (mode == Mode.SITE && site != null && badSites.size() < 3) {
            badSites.add(site.clone());
            site = null;
            if (findSite(p)) {
                since = now;
                log.accept(name + " " + label(kind) + ": туда не пройти, другая площадка " + site.getBlockX() + "," + site.getBlockZ());
                return;
            }
        }
        if (mode == Mode.WALK || mode == Mode.ARTY_WALK || mode == Mode.SITE) {
            ban(kind, now, 20 * 60);
            finish(now, "не дойти");
        }
    }

    void reset(Player p) {
        if (p != null && mode == Mode.ARTY_AIM && p.getGameMode() == org.bukkit.GameMode.SPECTATOR) {
            try { p.performCommand("artillery exit"); } catch (Throwable ignored) {}
        }
        if (p != null && p.isInsideVehicle() && mode == Mode.FLY) BotNms.keys(p, false, false, false, false, false, false);
        mode = Mode.NONE;
        hitbox = null;
        arty = null;
    }

    private void ban(String k, int now, int ticks) {
        if (k != null) banUntil.put(k, now + ticks);
    }

    private boolean banned(String k, int now) {
        Integer u = banUntil.get(k);
        return u != null && now < u;
    }

    private void finish(int now, String why) {
        if (why != null) log.accept(name + " " + label(kind) + ": " + why);
        mode = Mode.NONE;
        hitbox = null;
        arty = null;
        site = null;
        siteDir = null;
        nextPlan = now + 40;
    }

    static String label(String k) {
        if (JET.equals(k)) return "Су-30";
        if (SHIP.equals(k)) return "дирижабль";
        if (UAV.equals(k)) return "БПЛА";
        if (ARTY.equals(k)) return "артиллерия";
        return String.valueOf(k);
    }

    // =====================================================================  PDC MilitaryCraft

    /** Вид предмета-установщика: jet, airship, uav, arty или null. */
    static String itemKind(ItemStack it) {
        if (it == null || !it.hasItemMeta()) return null;
        for (NamespacedKey k : it.getPersistentDataContainer().getKeys()) {
            String n = k.getNamespace(), key = k.getKey();
            if ("jetcraft".equals(n) && "jet_item".equals(key)) return JET;
            if ("airshipcraft".equals(n) && "airship_item".equals(key)) return SHIP;
            if ("dronecraft".equals(n) && "drone_item".equals(key)) return UAV;
            if ("svoartillery".equals(n) && "artillery_item".equals(key)) return ARTY;
        }
        return null;
    }

    /** "jet:<id>", "airship:<id>", "uav:<id>" для любой части машины, иначе null. */
    static String partId(Entity e) {
        if (e == null) return null;
        PersistentDataContainer pdc = e.getPersistentDataContainer();
        for (NamespacedKey k : pdc.getKeys()) {
            String n = k.getNamespace(), key = k.getKey(), kind = null;
            if ("jetcraft".equals(n) && "jet_id".equals(key)) kind = JET;
            else if ("airshipcraft".equals(n) && "ship_id".equals(key)) kind = SHIP;
            else if ("dronecraft".equals(n) && "drone_id".equals(key)) kind = UAV;
            if (kind == null) continue;
            String v = null;
            try { v = pdc.get(k, org.bukkit.persistence.PersistentDataType.STRING); } catch (Throwable ignored) {}
            return kind + ":" + (v == null ? "?" : v);
        }
        return null;
    }

    static String kindOf(String id) { return id == null ? null : id.substring(0, id.indexOf(':')); }

    /** Машина, в которой сидит игрок (по сиденью или по частям рядом с ним), или null. */
    static String seatId(Player o) {
        Entity v = o.getVehicle();
        if (v == null) return null;
        String id = partId(v);
        if (id != null) return id;
        for (Entity e : v.getNearbyEntities(3, 3, 3)) {
            id = partId(e);
            if (id != null) return id;
        }
        return null;
    }

    static int itemSlot(Player p, String k) {
        for (int i = 0; i < 36; i++) if (k.equals(itemKind(p.getInventory().getItem(i)))) return i;
        return -1;
    }

    /** Пустая машина вида k ближе r: возвращает её хитбокс (Interaction), иначе null. */
    private Entity emptyVehicle(Player p, String k, double r) {
        Set<String> occupied = new HashSet<String>();
        for (Player o : p.getWorld().getPlayers()) {
            if (!o.isInsideVehicle()) continue;
            String id = seatId(o);
            if (id != null) occupied.add(id);
        }
        Entity best = null;
        double bd = r * r;
        for (Entity e : p.getNearbyEntities(r, 12, r)) {
            if (!(e instanceof Interaction)) continue;
            String id = partId(e);
            if (id == null || !k.equals(kindOf(id)) || occupied.contains(id)) continue;
            if (e.getLocation().getBlock().isLiquid()) continue;
            double d = e.getLocation().distanceSquared(p.getLocation());
            if (d < bd) { bd = d; best = e; }
        }
        return best;
    }

    // =====================================================================  планирование

    /**
     * Раз в секунду. danger - бой, бегство, лечение: тогда ничего не затеваем, а начатый путь
     * к машине бросаем. calm - спокойное дело (лут, обход): можно поставить артиллерию.
     */
    /** Пешая часть (идём к машине, ставим, идём к артиллерии) - бросаем, например от взрыва. */
    boolean abortWalk(int now, String why) {
        if (mode == Mode.WALK || mode == Mode.PLACE || mode == Mode.SITE || mode == Mode.ARTY_WALK || mode == Mode.ARTY_PLACE) {
            ban(kind, now, 20 * 15);
            finish(now, why);
            return true;
        }
        return false;
    }

    void plan(Player p, int now, boolean danger, boolean calm, boolean enemyClose) {
        if (mode == Mode.WALK || mode == Mode.PLACE || mode == Mode.SITE || mode == Mode.ARTY_WALK || mode == Mode.ARTY_PLACE) {
            if (enemyClose) { ban(kind, now, 20 * 20); finish(now, "враг рядом, не до техники"); }
            return;
        }
        if (mode != Mode.NONE || now < nextPlan || danger || enemyClose || p.isInsideVehicle()) return;
        nextPlan = now + 20 + rnd.nextInt(10);
        if (!BotNms.onGround(p) || BotNms.inWater(p) || p.getHealth() < 9) return;
        World w = p.getWorld();

        // 1. Артиллерия: готовая установка рядом и есть по кому бить.
        if (!banned(ARTY, now) && Arty.available()) {
            // Своя или брошенная установка в пределах 120 блоков: враг засвечен - идём стрелять.
            Object a = Arty.ready(p, 120);
            if (a != null) {
                Location tl = artyTarget.apply(Arty.block(a));
                if (tl != null) {
                    arty = a;
                    artyAim = tl;
                    kind = ARTY;
                    mode = Mode.ARTY_WALK;
                    since = now;
                    log.accept(name + " идёт к артиллерии бить по " + tl.getBlockX() + "," + tl.getBlockZ());
                    return;
                }
            }
            int s = itemSlot(p, ARTY);
            // Пушку ставят заранее, в тихую минуту (через 20-50 с после того, как она появилась),
            // а стреляют потом, когда засекут врага. Цель уже есть - ставим сразу.
            if (s < 0) artySeenAt = -1;
            else if (artySeenAt < 0) artySeenAt = now + 20 * (20 + rnd.nextInt(30));
            if (s >= 0 && calm && (artyTarget.apply(p.getLocation()) != null || now >= artySeenAt)) {
                slot = s;
                kind = ARTY;
                mode = Mode.ARTY_PLACE;
                since = now;
                log.accept(name + " ставит артиллерию");
                return;
            }
        }

        Player far = knownEnemy.apply(400.0);
        if (far == null) return;
        double fd = far.getLocation().distance(p.getLocation());
        // 2. БПЛА: цель в 30..220 блоках.
        // 3. Су-30: цель в 70..320 блоках.
        // 4. Дирижабль: цель в 35..170 блоках.
        List<String> order = new ArrayList<String>(Arrays.asList(UAV, JET, SHIP));
        Collections.shuffle(order, rnd);
        for (String k : order) {
            if (banned(k, now)) continue;
            double min = UAV.equals(k) ? 30 : JET.equals(k) ? 50 : 35, max = UAV.equals(k) ? 220 : JET.equals(k) ? 400 : 170;
            if (fd < min || fd > max) continue;
            // Своя машина на земле рядом - садимся (летать любят не все).
            Entity hb = emptyVehicle(p, k, 28);
            if (hb != null && rnd.nextDouble() < 0.55 + vehicleLove) {
                startWalk(p, k, hb, now);
                return;
            }
            int s = itemSlot(p, k);
            if (s >= 0) {
                slot = s;
                kind = k;
                mode = Mode.PLACE;
                since = now;
                known.clear();
                for (Entity e : p.getNearbyEntities(30, 14, 30)) if (partId(e) != null) known.add(e.getUniqueId());
                log.accept(name + " ставит " + label(k) + " на " + far.getName() + " (" + (int) fd + " бл.)");
                return;
            }
        }
    }

    private void startWalk(Player p, String k, Entity hb, int now) {
        kind = k;
        hitbox = hb;
        vehId = partId(hb);
        mode = Mode.WALK;
        since = now;
        log.accept(name + " идёт к " + label(k) + " у " + hb.getLocation().getBlockX() + "," + hb.getLocation().getBlockZ());
    }

    // =====================================================================  каждый тик

    /** true - бот занят машиной или установкой, остальное поведение в этот тик не нужно. */
    boolean tick(Player p, int now) {
        switch (mode) {
            case SITE: return site(p, now);
            case PLACE: return place(p, now);
            case WALK: return walk(p, now);
            case FLY: return fly(p, now);
            case ARTY_PLACE: return artyPlace(p, now);
            case ARTY_WALK: return artyWalk(p, now);
            case ARTY_AIM: return artyAim(p, now);
            default: return false;
        }
    }

    // ---------------------------------------------------------------------  установка машины

    private boolean place(Player p, int now) {
        if (now - since > 80) { ban(kind, now, 20 * 90); finish(now, "не поставил"); return false; }
        Entity fresh = null;
        for (Entity e : p.getNearbyEntities(30, 14, 30)) {
            if (!(e instanceof Interaction) || known.contains(e.getUniqueId())) continue;
            String id = partId(e);
            if (id != null && kind.equals(kindOf(id))) { fresh = e; break; }
        }
        if (fresh != null) { startWalk(p, kind, fresh, now); return true; }
        int t = now - since;
        if (t % 15 != 2) { motor.stop(p); return true; }
        if (slot < 0 || slot >= 36 || !kind.equals(itemKind(p.getInventory().getItem(slot)))) slot = itemSlot(p, kind);
        if (slot < 0 || !hold.test(slot)) { finish(now, "нет предмета"); return false; }
        Block spot = placeSpot(p);
        if (spot == null) {
            // Тут тесно (лес, дома, вода): ищем рядом открытое место и идём туда, как игрок.
            if (site == null) badSites.clear();
            if (site == null && findSite(p)) {
                mode = Mode.SITE;
                since = now;
                log.accept(name + " " + label(kind) + ": тут тесно, иду на площадку " + site.getBlockX() + "," + site.getBlockZ()
                    + " (" + (int) site.distance(p.getLocation()) + " бл.)");
                return false;
            }
            ban(kind, now, 20 * 40);
            finish(now, "нет места");
            return false;
        }
        Location eye = p.getEyeLocation();
        double cx = spot.getX() + 0.5, cy = spot.getY() + 1.0, cz = spot.getZ() + 0.5;
        if (!motor.aim(p, Motor.yawTo(cx - eye.getX(), cz - eye.getZ()), Motor.pitchTo(cx - eye.getX(), cy - eye.getY(), cz - eye.getZ()), 6f)) {
            since--;
            return true;
        }
        BotNms.useItemOn(p, spot.getX(), spot.getY(), spot.getZ(), 1);
        return true;
    }

    /**
     * Место для машины. Су-30 нужна полоса: по взгляду на 40 блоков ровно и без препятствий
     * (взлёт идёт с разгоном). Дирижаблю - простор над головой (он огромный). БПЛА - любой
     * твёрдый блок с воздухом над ним.
     */
    private Block placeSpot(Player p) {
        Location me = p.getLocation();
        World w = p.getWorld();
        Player far = knownEnemy.apply(400.0);
        Vector f = far != null ? far.getLocation().toVector().subtract(me.toVector()).setY(0) : me.getDirection().setY(0);
        if (f.lengthSquared() < 1e-6) f = new Vector(1, 0, 0);
        f.normalize();
        int[] angles = {0, 25, -25, 50, -50, 75, -75, 105, -105, 135, -135, 160, -160, 180};
        if (siteDir != null) f = siteDir.clone();
        for (int ang : angles) {
            Vector d = f.clone().rotateAroundY(Math.toRadians(ang));
            double cx = me.getX() + d.getX() * 2.6, cz = me.getZ() + d.getZ() * 2.6;
            Block ground = null;
            for (int gy = me.getBlockY() - 1; gy >= me.getBlockY() - 2; gy--) {
                Block b = w.getBlockAt((int) Math.floor(cx), gy, (int) Math.floor(cz));
                if (b.getType().isSolid()) { ground = b; break; }
            }
            if (ground == null || !ground.getRelative(0, 1, 0).isPassable() || !ground.getRelative(0, 2, 0).isPassable()) continue;
            if (JET.equals(kind) && !runway(w, ground, d)) continue;
            if (SHIP.equals(kind) && !headroom(w, ground, 4, 8)) continue;
            if (UAV.equals(kind) && !headroom(w, ground, 2, 6)) continue;
            placeYaw = Motor.yawTo(d.getX(), d.getZ());
            return ground;
        }
        return null;
    }

    /**
     * Площадка поблизости (до 70 блоков): твёрдая земля на досягаемой высоте, где машина
     * встанет. Ближние точки проверяем первыми; бюджет проверок ограничен, чтобы не тормозить.
     */
    private boolean findSite(Player p) {
        Location me = p.getLocation();
        World w = p.getWorld();
        Player far = knownEnemy.apply(400.0);
        Vector toward = far != null ? far.getLocation().toVector().subtract(me.toVector()).setY(0) : me.getDirection().setY(0);
        if (toward.lengthSquared() < 1e-6) toward = new Vector(1, 0, 0);
        toward.normalize();
        boolean jet = JET.equals(kind);
        // Су-30 нужна длинная полоса: в городе её ищем дальше и тщательнее.
        int budget = jet ? 160 : 70, rMax = jet ? 130 : 70;
        for (int r = 10; r <= rMax && budget > 0; r += 10) {
            int steps = Math.max(8, r / 3);
            for (int i = 0; i < steps && budget > 0; i++) {
                double a = Math.PI * 2 * i / steps + rnd.nextDouble() * 0.3;
                int x = (int) Math.floor(me.getX() + Math.cos(a) * r), z = (int) Math.floor(me.getZ() + Math.sin(a) * r);
                if (!insideBorder(w, x, z, 12)) continue;
                int gy = w.getHighestBlockYAt(x, z, org.bukkit.HeightMap.MOTION_BLOCKING_NO_LEAVES);
                Block g = w.getBlockAt(x, gy, z);
                boolean bad = false;
                for (Location b : badSites) if (b.getWorld() == w && Math.hypot(b.getX() - x, b.getZ() - z) < 8) bad = true;
                if (bad) continue;
                if (!g.getType().isSolid() || gy - me.getY() > 14 || me.getY() - gy > 40) continue;
                if (!g.getRelative(0, 1, 0).isPassable() || !g.getRelative(0, 2, 0).isPassable()) continue;
                budget--;
                Vector ok = null;
                if (JET.equals(kind)) {
                    for (int k = 0; k < 16 && ok == null; k++) {
                        Vector d = toward.clone().rotateAroundY(Math.toRadians(22.5 * ((k + 1) / 2) * (k % 2 == 0 ? 1 : -1)));
                        if (runway(w, g, d)) ok = d;
                    }
                } else if (ARTY.equals(kind)) {
                    for (int k = 0; k < 4 && ok == null; k++) {
                        Vector d = toward.clone().rotateAroundY(Math.toRadians(90 * k));
                        if (Arty.canPlace(g.getRelative(0, 1, 0).getLocation(), Motor.yawTo(d.getX(), d.getZ()))) ok = d;
                    }
                } else if (SHIP.equals(kind)) {
                    if (headroom(w, g, 4, 8)) ok = toward.clone();
                } else if (headroom(w, g, 2, 6)) ok = toward.clone();
                if (ok == null) continue;
                // Встаём на 2.6 блока позади точки, лицом по полосе.
                site = new Location(w, g.getX() + 0.5 - ok.getX() * 2.6, gy + 1, g.getZ() + 0.5 - ok.getZ() * 2.6);
                Block under = w.getBlockAt(site.getBlockX(), gy, site.getBlockZ());
                if (!under.getType().isSolid()) site = new Location(w, g.getX() + 0.5, gy + 1, g.getZ() + 0.5);
                siteDir = ok;
                return true;
            }
        }
        return false;
    }

    private boolean site(Player p, int now) {
        if (site == null) { finish(now, null); return false; }
        if (now - since > 20 * 30) { ban(kind, now, 20 * 60); finish(now, "не дошёл до площадки"); return false; }
        Location me = p.getLocation();
        if (Math.hypot(me.getX() - site.getX(), me.getZ() - site.getZ()) < 1.6 && Math.abs(me.getY() - site.getY()) < 2) {
            mode = ARTY.equals(kind) ? Mode.ARTY_PLACE : Mode.PLACE;
            since = now;
            known.clear();
            for (Entity e : p.getNearbyEntities(30, 14, 30)) if (partId(e) != null) known.add(e.getUniqueId());
            return true;
        }
        return false; // идёт навигатор бота (walkTarget)
    }

    /** Полоса для разбега: 40 блоков вперёд земля не выше полосы, воздух 4 блока, без воды. */
    private static boolean runway(World w, Block ground, Vector d) {
        int gy = ground.getY();
        for (double s = 0; s <= 40; s += 1.5) {
            int x = (int) Math.floor(ground.getX() + 0.5 + d.getX() * s), z = (int) Math.floor(ground.getZ() + 0.5 + d.getZ() * s);
            double half = s < 16 ? 5 : 3; // крылья широкие: на разбеге коридор 10 блоков, дальше он уже в воздухе
            for (double side = -half; side <= half + 0.01; side += half / 2) {
                int sx = (int) Math.floor(x + 0.5 - d.getZ() * side), sz = (int) Math.floor(z + 0.5 + d.getX() * side);
                for (int y = gy + 1; y <= gy + 4 + (int) (s / 8); y++) {
                    if (!w.getBlockAt(sx, y, sz).isPassable()) return false;
                }
            }
            if (s < 14 && !w.getBlockAt(x, gy, z).getType().isSolid()) return false;
            if (w.getBlockAt(x, gy + 1, z).isLiquid()) return false;
        }
        return true;
    }

    /** Над точкой в квадрате r на h блоков вверх нет твёрдых блоков (листья тоже мешают). */
    private static boolean headroom(World w, Block ground, int r, int h) {
        for (int dx = -r; dx <= r; dx += Math.max(1, r / 2)) {
            for (int dz = -r; dz <= r; dz += Math.max(1, r / 2)) {
                for (int y = 1; y <= h; y++) {
                    if (!w.getBlockAt(ground.getX() + dx, ground.getY() + y, ground.getZ() + dz).isPassable()) return false;
                }
            }
        }
        return true;
    }

    // ---------------------------------------------------------------------  посадка

    private boolean walk(Player p, int now) {
        if (hitbox == null || !hitbox.isValid()) { finish(now, "машина пропала"); return false; }
        if (now - since > 20 * 30) { ban(kind, now, 20 * 60); finish(now, "долго иду"); return false; }
        if (p.isInsideVehicle()) {
            String id = seatId(p);
            if (id != null && kind.equals(kindOf(id))) { startFly(p, now); return true; }
        }
        // Кто-то уже сел.
        for (Player o : p.getWorld().getPlayers()) {
            if (o != p && o.isInsideVehicle() && vehId != null && vehId.equals(seatId(o))) { ban(kind, now, 20 * 30); finish(now, "занято"); return false; }
        }
        Location eye = p.getEyeLocation();
        // Из частей этой машины берём ближнюю к нам: у большой машины их много.
        if ((now - since) % 10 == 0) {
            double best = eye.distance(hitbox.getLocation());
            for (Entity e : p.getNearbyEntities(16, 16, 16)) {
                if (!(e instanceof Interaction) || vehId == null || !vehId.equals(partId(e))) continue;
                double dd = eye.distance(e.getLocation().add(0, Math.min(1.0, ((Interaction) e).getInteractionHeight() / 2), 0));
                if (dd < best - 0.5) { best = dd; hitbox = e; }
            }
        }
        Location hl = hitbox.getLocation();
        double d = eye.distance(hl.clone().add(0, Math.min(1.0, hitbox.getHeight() / 2), 0));
        double reach = 2.6 + ((Interaction) hitbox).getInteractionWidth() / 2;
        if (d > reach) return false; // ведёт навигатор
        motor.stop(p);
        double ty = hl.getY() + Math.min(1.0, ((Interaction) hitbox).getInteractionHeight() / 2);
        if (!motor.aim(p, Motor.yawTo(hl.getX() - eye.getX(), hl.getZ() - eye.getZ()),
                Motor.pitchTo(hl.getX() - eye.getX(), ty - eye.getY(), hl.getZ() - eye.getZ()), 8f)) return true;
        if ((now - since) % 10 == 0) {
            // С пустой рукой: предмет в руке (блок, ствол) мог бы сработать вместо посадки.
            BotNms.sneak(p, false);
            BotNms.interact(p, hitbox);
            // Сели: БПЛА сразу летит туда, куда смотрим, а смотрели вниз на хитбокс - поднимаем взгляд.
            if (p.isInsideVehicle()) {
                float up = UAV.equals(kind) ? -35f : 0f;
                BotNms.look(p, p.getLocation().getYaw(), up);
                motor.sync(p);
            }
        }
        return true;
    }

    // ---------------------------------------------------------------------  полёт: общее

    private Player tgt;
    private int hiddenSince = -1;
    private double orbit;
    private double lastNear = -1;
    private int tgtCheck, flyLimit, lastShot, lastBomb, shots, bombs, lastHurtTick, exitAt;
    private double lastHp;
    private Location prev;
    private Vector vel = new Vector();
    private int phase;
    private int phaseSince;
    private float cmdYaw;
    private int alignUntil;
    private Location homeAt;
    private int sneakTicks;

    private void startFly(Player p, int now) {
        mode = Mode.FLY;
        since = now;
        phase = 0;
        phaseSince = now;
        shots = 0;
        bombs = 0;
        lastShot = now;
        lastBomb = now;
        exitAt = -1;
        sneakTicks = 0;
        hiddenSince = -1;
        lastNear = -1;
        attack = 0;
        prev = p.getLocation();
        vel = new Vector();
        lastHp = p.getHealth();
        lastHurtTick = -1000;
        homeAt = p.getLocation();
        tgt = knownEnemy.apply(UAV.equals(kind) ? 260.0 : 360.0);
        flyLimit = UAV.equals(kind) ? 20 * 75 : JET.equals(kind) ? 20 * (70 + rnd.nextInt(40)) : 20 * (90 + rnd.nextInt(60));
        cmdYaw = p.getLocation().getYaw();
        motor.sync(p);
        log.accept(name + " в " + label(kind) + (tgt != null ? ", цель " + tgt.getName() : ""));
        if (rnd.nextDouble() < 0.3) mgr.chat(p, BotChatter.Topic.PILOT, 1.0, null, null);
        else mgr.teamSay(p, BotChatter.Topic.T_VEHICLE, 0.35);
    }

    private int flyTick = -1000;

    /** Сидим в машине или только что из неё вышли (подрыв, катапульта): урон гасит сам MilitaryCraft. */
    boolean immune(int now) { return mode == Mode.FLY || now - flyTick < 60; }

    private boolean fly(Player p, int now) {
        flyTick = now;
        if (!p.isInsideVehicle()) {
            // Вылетели (подрыв БПЛА вернул пилота к стойке, катапульта, машину сбили).
            BotNms.keys(p, false, false, false, false, false, false);
            BotNms.sneak(p, false);
            ban(kind, now, UAV.equals(kind) ? 20 * 30 : 20 * 120);
            finish(now, "вышел (" + (now - since) / 20 + " с, ф" + phase + ", v=" + String.format(java.util.Locale.ROOT, "%.2f", vel.length())
                + (prev != null ? " у " + prev.getBlockX() + "," + prev.getBlockY() + "," + prev.getBlockZ() : "") + ")");
            return false;
        }
        Location me = p.getLocation();
        if (prev != null && prev.getWorld().equals(me.getWorld())) vel = me.toVector().subtract(prev.toVector());
        prev = me.clone();
        if (p.getHealth() < lastHp - 0.5) lastHurtTick = now;
        lastHp = p.getHealth();
        // Выход: держим присед несколько тиков (у БПЛА выход - двойной присед).
        if (exitAt >= 0) {
            BotNms.keys(p, false, false, false, false, false, true);
            BotNms.sneak(p, ++sneakTicks % 4 != 3);
            if (now - exitAt > 40) { BotNms.sneak(p, false); p.leaveVehicle(); }
            return true;
        }
        if (now >= tgtCheck) {
            tgtCheck = now + 20;
            Player n = knownEnemy.apply(UAV.equals(kind) ? 260.0 : 360.0);
            if (tgt == null || tgt.isDead() || !tgt.isOnline() || tgt.getGameMode() != org.bukkit.GameMode.SURVIVAL
                    || !tgt.getWorld().equals(me.getWorld())) tgt = n;
            else if (n != null && n != tgt && n.getLocation().distance(me) < tgt.getLocation().distance(me) * 0.6) tgt = n;
        }
        if ((now - since) % 20 == 0 && mgr.skill().debug || (now - since) % 40 == 0) {
            log.accept(name + " " + label(kind) + " полёт " + (now - since) / 20 + "с: " + me.getBlockX() + "," + me.getBlockY() + "," + me.getBlockZ()
                + " v=" + String.format(java.util.Locale.ROOT, "%.2f", vel.length()) + " взгляд " + (int) me.getPitch()
                + (tgt != null ? " до цели " + (int) tgt.getLocation().distance(me) : " без цели") + " ф" + phase + "/" + attack + " р" + shots + " б" + bombs);
        }
        if (UAV.equals(kind)) return uav(p, now, me);
        if (JET.equals(kind)) return jet(p, now, me);
        return ship(p, now, me);
    }

    private void bail(Player p, int now, String why) {
        if (exitAt >= 0) return;
        exitAt = now;
        sneakTicks = 0;
        log.accept(name + " " + label(kind) + ": выхожу (" + why + ")");
    }

    private static double ground(World w, double x, double z, double fallback) {
        int bx = (int) Math.floor(x), bz = (int) Math.floor(z);
        if (!w.isChunkLoaded(bx >> 4, bz >> 4)) return fallback;
        return w.getHighestBlockYAt(bx, bz);
    }

    /** Самая высокая земля по курсу (yaw) на dist блоков вперёд. */
    private static double groundAhead(World w, Location me, Vector dir, double dist) {
        Vector d = dir.clone().setY(0);
        if (d.lengthSquared() < 1e-6) return ground(w, me.getX(), me.getZ(), me.getY() - 30);
        d.normalize();
        double best = -1e9;
        for (double s = 0; s <= dist; s += 4) {
            best = Math.max(best, ground(w, me.getX() + d.getX() * s, me.getZ() + d.getZ() * s, me.getY() - 30));
        }
        return best;
    }

    private static Vector dirOf(float yaw, float pitch) {
        double ry = Math.toRadians(yaw), rp = Math.toRadians(pitch);
        return new Vector(-Math.sin(ry) * Math.cos(rp), -Math.sin(rp), Math.cos(ry) * Math.cos(rp));
    }

    private static double angle(Vector a, Vector b) {
        if (a.lengthSquared() < 1e-6 || b.lengthSquared() < 1e-6) return 180;
        return Math.toDegrees(a.angle(b));
    }

    private static boolean clearLine(Location a, Location b) {
        Vector d = b.toVector().subtract(a.toVector());
        double len = d.length();
        if (len < 0.5) return true;
        RayTraceResult r = a.getWorld().rayTraceBlocks(a, d.multiply(1 / len), len - 0.5, FluidCollisionMode.NEVER, true);
        return r == null;
    }

    /** Точка упреждения: где будет цель через время полёта снаряда со скоростью speed. */
    private static Location lead(Location from, Player t, double speed) {
        Location tl = t.getLocation().add(0, 0.9, 0);
        Vector tv = t.getVelocity().clone().setY(0);
        if (t.isInsideVehicle() && t.getVehicle() != null) tv = t.getVehicle().getVelocity().clone().setY(0);
        double time = from.distance(tl) / Math.max(0.5, speed);
        time = Math.min(time, 40);
        return tl.add(tv.multiply(time * 0.8));
    }

    /** Безопасная точка для выхода: к центру зоны, подальше от известного врага. */
    private Location safePoint(Player p) {
        World w = p.getWorld();
        Location c = w.getWorldBorder().getCenter();
        Location me = p.getLocation();
        Vector to = c.toVector().subtract(me.toVector()).setY(0);
        double len = to.length();
        Location s = len < 40 ? me.clone() : me.clone().add(to.multiply(Math.min(1.0, 60 / len)));
        Player e = knownEnemy.apply(120.0);
        if (e != null) {
            Vector away = s.toVector().subtract(e.getLocation().toVector()).setY(0);
            if (away.lengthSquared() > 1e-6) s.add(away.normalize().multiply(60));
        }
        double half = w.getWorldBorder().getSize() / 2 - 25;
        s.setX(Math.max(c.getX() - half, Math.min(c.getX() + half, s.getX())));
        s.setZ(Math.max(c.getZ() - half, Math.min(c.getZ() + half, s.getZ())));
        return s;
    }

    private static boolean insideBorder(World w, double x, double z, double margin) {
        org.bukkit.WorldBorder wb = w.getWorldBorder();
        double half = wb.getSize() / 2 - margin;
        return Math.abs(x - wb.getCenter().getX()) < half && Math.abs(z - wb.getCenter().getZ()) < half;
    }

    // ---------------------------------------------------------------------  БПЛА

    /**
     * БПЛА-камикадзе: набираем высоту над землёй, идём к цели, в 60 блоках пикируем ей под
     * ноги с упреждением, по пути пускаем ракеты, когда нос смотрит на неё, вплотную подрыв.
     */
    private boolean uav(Player p, int now, Location me) {
        World w = me.getWorld();
        if (now - since > flyLimit) { bail(p, now, "заряд кончается"); return true; }
        if (tgt == null) {
            if (now - since > 20 * 8) bail(p, now, "нет цели");
            // Без цели кружим над местом, поглядывая вокруг.
            BotNms.look(p, Motor.wrap(me.getYaw() + 8f), -5f);
            return true;
        }
        if (!insideBorder(w, me.getX(), me.getZ(), 5)) { bail(p, now, "у края зоны"); return true; }
        double g = ground(w, me.getX(), me.getZ(), me.getY() - 20);
        Location aim = lead(me, tgt, 1.7);
        aim.setY(tgt.getLocation().getY() + 0.6);
        double flat = Math.hypot(aim.getX() - me.getX(), aim.getZ() - me.getZ());
        double dist = me.distance(aim);
        float yaw, pitch;
        if (now - since < 25) {
            // Взлёт: сначала вверх.
            yaw = Motor.yawTo(aim.getX() - me.getX(), aim.getZ() - me.getZ());
            pitch = -40f;
        } else {
            yaw = Motor.yawTo(aim.getX() - me.getX(), aim.getZ() - me.getZ());
            boolean sees = clearLine(me, aim);
            if (sees || flat > 45) hiddenSince = -1;
            else if (hiddenSince < 0) { hiddenSince = now; orbit = Math.atan2(me.getZ() - aim.getZ(), me.getX() - aim.getX()); }
            // Цель спряталась рядом: облетаем её кругом пониже, ищем окно или угол, откуда видно.
            // Не нашли за 8 с - таран с орбиты прямо в неё: стена или крыша рядом, взрыв достанет.
            boolean hidden = !sees && hiddenSince >= 0;
            if (hidden && now - hiddenSince > 20 * 8 && dist < 20) {
                pitch = Motor.pitchTo(aim.getX() - me.getX(), aim.getY() - me.getY(), aim.getZ() - me.getZ());
            } else if (hidden) {
                orbit += 0.11;
                double ox = aim.getX() + Math.cos(orbit) * 12, oz = aim.getZ() + Math.sin(orbit) * 12;
                double oy = Math.max(aim.getY() + 6, ground(w, ox, oz, aim.getY() + 30) + 4);
                yaw = Motor.yawTo(ox - me.getX(), oz - me.getZ());
                pitch = Motor.pitchTo(ox - me.getX(), oy - me.getY(), oz - me.getZ());
                pitch = Math.max(-45f, Math.min(45f, pitch));
            } else if (flat > 55) {
                // Подход на высоте: над рельефом по линии на цель (и над самой целью).
                Vector heading = new Vector(aim.getX() - me.getX(), 0, aim.getZ() - me.getZ());
                double need = Math.max(groundAhead(w, me, heading, Math.min(flat, 70)) + 14, aim.getY() + 10);
                need = Math.min(need, 280);
                pitch = (float) Math.max(-50, Math.min(35, -(need - me.getY()) * 2.5));
            } else {
                // Атака: нос прямо в точку упреждения.
                pitch = Motor.pitchTo(aim.getX() - me.getX(), aim.getY() - me.getY(), aim.getZ() - me.getZ());
            }
        }
        // Земля по курсу (не у самой цели) - вверх: смотрим лучом вперёд и чуть вниз.
        if (dist > 10 && vel.lengthSquared() > 0.5 && !(hiddenSince >= 0 && now - hiddenSince > 20 * 8 && dist < 20)) {
            Vector f = vel.clone().normalize();
            RayTraceResult hit = w.rayTraceBlocks(me, f, 26, FluidCollisionMode.NEVER, true);
            if (hit != null && hit.getHitPosition().distance(aim.toVector()) > 6) pitch = -55f;
        }
        BotNms.look(p, yaw, pitch);
        motor.sync(p);
        BotNms.keys(p, false, false, false, false, false, false);
        // Ракета летит 2.6 бл/тик плюс скорость БПЛА: своё упреждение.
        Location raim = lead(me, tgt, 4.3);
        Vector toAim = raim.toVector().subtract(me.toVector());
        // Ракеты: нос на цели (по движению), 12..70 блоков, видно.
        if (shots < 4 && now - lastShot >= 8 && now - since > 22 && dist > 12 && dist < 70
                && angle(vel, toAim) < 5 && clearLine(me, tgt.getEyeLocation())) {
            BotNms.useItem(p, false);
            shots++;
            lastShot = now;
        }
        // Подрыв вплотную (боеголовка: 40 урона и воронка). ЛКМ в воздух: луч взгляда упирается
        // в хитбокс самого БПЛА, и обычный взмах сервер считает ударом по нему, а не кликом.
        double near = me.distance(tgt.getLocation().add(0, 0.9, 0));
        boolean passing = near < 5 && lastNear >= 0 && near > lastNear + 0.2;
        lastNear = near;
        if (now - since > 22 && (near < 2.4 || passing)) {
            BotNms.clickAir(p);
            log.accept(name + " подрывает БПЛА у " + tgt.getName() + " (" + String.format(java.util.Locale.ROOT, "%.1f", near) + " бл.)");
        }
        return true;
    }

    // ---------------------------------------------------------------------  Су-30

    /**
     * Су-30: разбег по полосе и взлёт, полёт на 30 над землёй, заход на цель с пикированием
     * и ракетами по носу, выход из пике, разворот и новый заход. Над целью в горизонте бомба
     * с упреждением по скорости. Время вышло, ранен или целей нет - уходим к безопасной точке,
     * набираем высоту и катапультируемся (самолёт улетает сам).
     */
    private boolean jet(Player p, int now, Location me) {
        World w = me.getWorld();
        double speed = vel.length();
        double g = ground(w, me.getX(), me.getZ(), me.getY() - 30);
        double agl = me.getY() - g;
        boolean boost = false;
        float yaw, pitch;
        // Фазы: 0 разбег, 1 набор, 2 полёт к цели и атака, 3 уход на безопасную точку.
        if (phase == 0) {
            yaw = placeYawOr(me);
            pitch = speed > 0.72 ? -22f : 0f;
            BotNms.look(p, yaw, pitch);
            motor.sync(p);
            BotNms.keys(p, true, false, false, false, false, false);
            if (agl > 6) { phase = 1; phaseSince = now; }
            else if (now - since > 120 && speed < 0.2) { bail(p, now, "не взлетел"); }
            return true;
        }
        boolean end = now - since > flyLimit || tgt == null && now - since > 20 * 15
            || now - lastHurtTick < 10 && p.getHealth() < 10 || shots >= 24;
        if (end && phase < 3) { phase = 3; phaseSince = now; homeAt = safePoint(p); }
        if (phase == 1) {
            yaw = me.getYaw();
            pitch = -28f;
            if (agl > 24 || now - phaseSince > 80) { phase = 2; phaseSince = now; }
        } else if (phase == 3) {
            double fx = homeAt.getX() - me.getX(), fz = homeAt.getZ() - me.getZ();
            double fl = Math.hypot(fx, fz);
            yaw = Motor.yawTo(fx, fz);
            double need = Math.max(groundAhead(w, me, new Vector(fx, 0, fz), 60), g) + 26;
            pitch = (float) Math.max(-30, Math.min(20, -(need - me.getY()) * 1.5));
            // Над безопасной точкой и высоко - прыгаем (медленное падение 6 с).
            // Медленное падение 6 с хватает примерно на 35 блоков: прыгаем не выше 30.
            if ((fl < 30 || now - phaseSince > 20 * 25) && agl > 14 && agl < 30
                    && insideBorder(w, me.getX(), me.getZ(), 25) && !allyNear.test(me, 25.0)) {
                bail(p, now, "задание выполнено");
            }
        } else {
            if (tgt == null) {
                yaw = me.getYaw() + 3f; // ищем: широкий круг
                double need = g + 32;
                pitch = (float) Math.max(-25, Math.min(20, -(need - me.getY()) * 1.5));
            } else {
                Location tl = tgt.getLocation();
                double tg = ground(w, tl.getX(), tl.getZ(), tl.getY());
                Location aim = lead(me, tgt, 3.4 + speed);
                aim.setY(tl.getY() + 0.3); // в ноги: недолёт в землю рядом тоже ранит
                Vector toAim = aim.toVector().subtract(me.toVector());
                double flat = Math.hypot(toAim.getX(), toAim.getZ());
                double dist = toAim.length();
                // Заход с запасом высоты: пикирование под 20-30 градусов даёт 3-4 с на пуски.
                double cruise = Math.min(225, Math.max(groundAhead(w, me, toAim, 60) + 28, Math.max(tl.getY(), tg) + 48));
                yaw = Motor.yawTo(toAim.getX(), toAim.getZ());
                // Фаза 2: 0 - подход, 1 - пикирование, 2 - уход после захода.
                if (attack == 2) {
                    // Проходим дальше и разворачиваемся (радиус ~15 блоков).
                    yaw = Motor.wrap(Motor.yawTo(toAim.getX(), toAim.getZ()) + 180f);
                    pitch = (float) Math.max(-35, Math.min(15, -(cruise - me.getY()) * 1.5));
                    // Отходим на дистанцию захода: иначе самолёт крутится над целью и не пикирует.
                    if (flat > 115 && now - attackSince > 30 || now - attackSince > 20 * 9) { attack = 0; attackSince = now; }
                } else if (attack == 1) {
                    float dive = Motor.pitchTo(toAim.getX(), toAim.getY(), toAim.getZ());
                    pitch = Math.min(50f, dive);
                    // Ракеты летят по носу (нос догоняет камеру 6 град/тик, разброс 1.2 град):
                    // стреляем, когда камера 3 тика стоит на точке упреждения и нос её догнал.
                    float dy = Math.abs(Motor.wrap(yaw - aimYaw)), dp = Math.abs(pitch - aimPitch);
                    steady = dy + dp < 1.6f ? steady + 1 : 0;
                    aimYaw = yaw;
                    aimPitch = pitch;
                    if (now - lastShot >= 7 && now - since > 45 && steady >= 3 && dist > 18 && dist < 105
                            && clearLine(me, tgt.getEyeLocation())) {
                        BotNms.swing(p);
                        shots++;
                        lastShot = now;
                    }
                    // Выход из пике: низко или близко.
                    if (agl < 14 || dist < 38 || me.getY() - tl.getY() < 9 || now - attackSince > 20 * 8) {
                        attack = 2;
                        attackSince = now;
                        mgr.chat(p, BotChatter.Topic.DRONE, 0.08, null, null);
                    }
                } else {
                    pitch = (float) Math.max(-30, Math.min(25, -(cruise - me.getY()) * 1.5));
                    // Издалека форсаж (с паузами, чтобы не перегреть).
                    boost = flat > 170 && (now / 40) % 3 != 2;
                    // Проскочили близко, не зайдя в пике (бомба уже ушла) - на отход.
                    if (flat < 55 && now - attackSince > 40) { attack = 2; attackSince = now; }
                    // Цель впереди на 70..140 и мы выше неё - заходим в пике.
                    if (flat < 140 && flat > 70 && me.getY() - tl.getY() > 26 && angle(new Vector(-Math.sin(Math.toRadians(me.getYaw())), 0, Math.cos(Math.toRadians(me.getYaw()))), toAim.clone().setY(0)) < 30) {
                        attack = 1;
                        attackSince = now;
                    }
                    // Бомба: летим ровно над целью, упреждение по скорости.
                    double h = me.getY() - tl.getY();
                    if (h > 8 && now - lastBomb > 32 && bombs < 6) {
                        double tFall = Math.sqrt(2 * h / 0.06);
                        Vector hv = vel.clone().setY(0);
                        Location drop = me.clone().add(hv.multiply(tFall));
                        if (Math.hypot(drop.getX() - tl.getX(), drop.getZ() - tl.getZ()) < 4.5
                                && !allyNear.test(tl, 10.0)) {
                            BotNms.useItem(p, false);
                            bombs++;
                            lastBomb = now;
                        }
                    }
                }
            }
        }
        // Земля по курсу: тянем вверх.
        Vector f = vel.lengthSquared() > 0.01 ? vel.clone().normalize() : dirOf(me.getYaw(), 0);
        RayTraceResult hit = w.rayTraceBlocks(me, f, Math.max(20, speed * 18), FluidCollisionMode.NEVER, true);
        // В пике луч упирается в землю у самой цели - это не повод выходить.
        boolean nearAim = hit != null && attack == 1 && tgt != null
            && hit.getHitPosition().distance(tgt.getLocation().toVector()) < 12 && agl > 13
            && hit.getHitPosition().distance(me.toVector()) > 24; // ближе - выводить уже пора (нос 6 град/тик)
        if (hit != null && !nearAim || agl < 9) pitch = -40f;
        // Потолок: выше 230 начинается урон.
        if (me.getY() > 228) pitch = Math.max(pitch, 15f);
        // Край зоны: разворачиваемся к центру.
        if (!insideBorder(w, me.getX(), me.getZ(), 40)) {
            Location c = w.getWorldBorder().getCenter();
            yaw = Motor.yawTo(c.getX() - me.getX(), c.getZ() - me.getZ());
        }
        BotNms.look(p, Motor.wrap(yaw), Math.max(-60f, Math.min(60f, pitch)));
        motor.sync(p);
        // Газ всегда: медленнее 90 км/ч самолёт проседает.
        BotNms.keys(p, true, false, false, false, boost, false);
        return true;
    }

    private int attack, attackSince, steady;
    private float aimYaw, aimPitch;

    private float placeYawOr(Location me) {
        return Math.abs(Motor.wrap(placeYaw - me.getYaw())) < 90 ? placeYaw : me.getYaw();
    }

    // ---------------------------------------------------------------------  дирижабль

    /**
     * Дирижабль: вертикальный подъём, медленный подход на 18 над целью, над ней зависаем
     * (тормоз S) и кладём бомбы с поправкой на снос. Ранили (дирижабль хрупкий), время вышло,
     * целей нет - садимся и выходим.
     */
    private boolean ship(Player p, int now, Location me) {
        World w = me.getWorld();
        double g = ground(w, me.getX(), me.getZ(), me.getY() - 30);
        double agl = me.getY() - g;
        double speed = Math.hypot(vel.getX(), vel.getZ());
        boolean landing = phase == 3;
        if (!landing && (now - since > flyLimit || tgt == null && now - since > 20 * 20 || now - lastHurtTick < 10 || bombs >= 16)) {
            phase = 3;
            phaseSince = now;
            landing = true;
            log.accept(name + " дирижабль: снижаюсь");
        }
        if (landing) {
            BotNms.look(p, me.getYaw(), 55f);
            motor.sync(p);
            BotNms.keys(p, false, speed > 0.05, false, false, false, false);
            if (agl < 3.2 || now - phaseSince > 20 * 40) bail(p, now, "сели");
            return true;
        }
        if (tgt == null) {
            BotNms.look(p, me.getYaw(), agl < 12 ? -40f : 0f);
            motor.sync(p);
            BotNms.keys(p, false, speed > 0.05, false, false, agl < 8, false);
            return true;
        }
        Location tl = tgt.getLocation();
        double tg = ground(w, tl.getX(), tl.getZ(), tl.getY());
        double h = Math.max(4, me.getY() - tl.getY());
        double tFall = Math.sqrt(2 * h / 0.045);
        // Куда упадёт бомба, если сбросить сейчас (она сохраняет скорость дирижабля).
        Location drop = me.clone().add(vel.clone().setY(0).multiply(tFall));
        double dx = tl.getX() - drop.getX(), dz = tl.getZ() - drop.getZ();
        double flat = Math.hypot(tl.getX() - me.getX(), tl.getZ() - me.getZ());
        Vector heading = new Vector(tl.getX() - me.getX(), 0, tl.getZ() - me.getZ());
        double wantY = Math.min(225, Math.max(Math.max(tl.getY(), tg) + 18,
            Math.max(g, flat > 3 ? groundAhead(w, me, heading, Math.min(flat, 35)) : g) + 12));
        double dy = wantY - me.getY();
        float yaw = Motor.yawTo(tl.getX() - me.getX(), tl.getZ() - me.getZ());
        // Цель позади после прохода: держим курс ещё немного, иначе разворот на месте над ней.
        boolean overshot = flat < 14 && speed > 0.1 && vel.clone().setY(0).dot(new Vector(tl.getX() - me.getX(), 0, tl.getZ() - me.getZ())) < 0;
        if (overshot) yaw = cmdYaw;
        // Поворот медленный (1.6°/тик): после смены курса ждём, пока нос дойдёт.
        if (Math.abs(Motor.wrap(yaw - cmdYaw)) > 20) {
            alignUntil = now + (int) (Math.abs(Motor.wrap(yaw - cmdYaw)) / 1.6f) + 4;
            cmdYaw = yaw;
        }
        boolean takeoff = now - since < 60 && agl < 10;
        float pitch = takeoff ? -45f : (float) Math.max(-45, Math.min(45, -dy * 3));
        BotNms.look(p, yaw, pitch);
        motor.sync(p);
        // Бомбовый заход: идём над целью полным ходом (бомба летит вперёд вместе с дирижаблем,
        // упреждение считаем по скорости), проскочили - разворот и новый заход. Висеть над
        // целью без хода бесполезно: бомба падает отвесно, а цель отходит на пару шагов.
        boolean fwd = !takeoff && now >= alignUntil;
        // Удар о склон на полном ходу (от 0.30 бл/тик) уничтожает дирижабль: смотрим вперёд
        // по курсу на корпус (ниже пилота), перед стеной гасим ход и набираем высоту.
        boolean wall = false;
        Vector hd = vel.clone().setY(0);
        if (hd.lengthSquared() < 0.004) hd = dirOf(cmdYaw, 0);
        hd.normalize();
        for (double d = 3; d <= 20 && !wall; d += 1.5) {
            for (int yy = -7; yy <= 3 && !wall; yy += 2) {
                if (w.getBlockAt((int) Math.floor(me.getX() + hd.getX() * d), (int) Math.floor(me.getY() + yy),
                        (int) Math.floor(me.getZ() + hd.getZ() * d)).getType().isSolid()) wall = true;
            }
        }
        if (overshot) fwd = true;
        if (wall) {
            fwd = false;
            BotNms.look(p, yaw, -45f);
            motor.sync(p);
        }
        BotNms.keys(p, fwd, wall && speed > 0.12, false, false, takeoff || dy > 10 || wall, false);
        if (now - lastBomb >= 26 && !takeoff && Math.hypot(dx, dz) < 3.5 && h > 6 && !allyNear.test(tl, 9.0)) {
            BotNms.useItem(p, false);
            bombs++;
            lastBomb = now;
            if (bombs == 1) mgr.chat(p, BotChatter.Topic.DRONE, 0.2, null, null);
        }
        return true;
    }

    // =====================================================================  артиллерия

    private Object arty;
    private Location artyAim;
    private int aimStage, aimAt;

    private boolean artyPlace(Player p, int now) {
        if (now - since > 80) { ban(ARTY, now, 20 * 90); finish(now, "не поставил"); return false; }
        Object fresh = Arty.near(p, 7);
        if (fresh != null && (now - since) > 3) {
            arty = fresh;
            artyAim = artyTarget.apply(Arty.block(fresh));
            if (artyAim == null) { finish(now, "поставил, целей пока нет"); ban(ARTY, now, 20 * 20); return false; }
            mode = Mode.ARTY_WALK;
            since = now;
            return true;
        }
        int t = now - since;
        if (t % 15 != 2) { motor.stop(p); return true; }
        if (slot < 0 || slot >= 36 || !ARTY.equals(itemKind(p.getInventory().getItem(slot)))) slot = itemSlot(p, ARTY);
        if (slot < 0 || !hold.test(slot)) { finish(now, "нет предмета"); return false; }
        Location me = p.getLocation();
        World w = me.getWorld();
        Block spot = null;
        float baseYaw = siteDir != null ? Motor.yawTo(siteDir.getX(), siteDir.getZ()) : me.getYaw();
        for (int ang = 0; ang < 360 && spot == null; ang += 45) {
            Vector d = dirOf(baseYaw + ang, 0);
            for (double s = 2.6; s <= 3.6 && spot == null; s += 1) {
                int x = (int) Math.floor(me.getX() + d.getX() * s), z = (int) Math.floor(me.getZ() + d.getZ() * s);
                for (int y = me.getBlockY(); y >= me.getBlockY() - 2; y--) {
                    Block b = w.getBlockAt(x, y, z);
                    if (!b.getType().isSolid()) continue;
                    if (Arty.canPlace(b.getRelative(0, 1, 0).getLocation(), Motor.yawTo(d.getX(), d.getZ()))) spot = b;
                    break;
                }
            }
        }
        if (spot == null) {
            // Пушке нужна ровная площадка 5 на 7: ищем поблизости и идём туда.
            if (site == null) badSites.clear();
            if (site == null && findSite(p)) {
                mode = Mode.SITE;
                since = now;
                log.accept(name + " артиллерия: тут тесно, иду на площадку " + site.getBlockX() + "," + site.getBlockZ());
                return false;
            }
            ban(ARTY, now, 20 * 40);
            finish(now, "нет места под установку");
            return false;
        }
        Location eye = p.getEyeLocation();
        double cx = spot.getX() + 0.5, cy = spot.getY() + 1.0, cz = spot.getZ() + 0.5;
        if (!motor.aim(p, Motor.yawTo(cx - eye.getX(), cz - eye.getZ()), Motor.pitchTo(cx - eye.getX(), cy - eye.getY(), cz - eye.getZ()), 6f)) {
            since--;
            return true;
        }
        BotNms.useItemOn(p, spot.getX(), spot.getY(), spot.getZ(), 1);
        return true;
    }

    private boolean artyWalk(Player p, int now) {
        if (arty == null || !Arty.operational(arty)) { finish(now, "установки нет"); return false; }
        if (now - since > 20 * 25) { ban(ARTY, now, 20 * 60); finish(now, "долго иду к установке"); return false; }
        Location b = Arty.block(arty);
        if (b == null || !b.getWorld().equals(p.getWorld())) { finish(now, "установка в другом мире"); return false; }
        Location eye = p.getEyeLocation();
        Location c = b.clone().add(0.5, 0.5, 0.5);
        if (eye.distance(c) > 3.6) return false; // ведёт навигатор
        motor.stop(p);
        if (!motor.aim(p, Motor.yawTo(c.getX() - eye.getX(), c.getZ() - eye.getZ()),
                Motor.pitchTo(c.getX() - eye.getX(), c.getY() - eye.getY(), c.getZ() - eye.getZ()), 6f)) return true;
        // Пустая рука или не блок: иначе ПКМ по установке поставил бы блок.
        if (p.getInventory().getItemInMainHand().getType().isBlock() && !p.getInventory().getItemInMainHand().getType().isAir()) {
            for (int i = 0; i < 9; i++) {
                ItemStack it = p.getInventory().getItem(i);
                if (it == null || it.getType().isAir() || !it.getType().isBlock()) { hold.test(i); break; }
            }
        }
        if ((now - since) % 12 == 0) {
            BotNms.useItemOn(p, b.getBlockX(), b.getBlockY(), b.getBlockZ(), 1);
        }
        if (p.getGameMode() == org.bukkit.GameMode.SPECTATOR) {
            mode = Mode.ARTY_AIM;
            since = now;
            aimStage = 0;
            aimAt = now + 15 + rnd.nextInt(20); // осматривается, вбивает координаты
        }
        return true;
    }

    private boolean artyAim(Player p, int now) {
        if (p.getGameMode() != org.bukkit.GameMode.SPECTATOR) {
            ban(ARTY, now, 20 * 25);
            finish(now, aimStage > 0 ? "отстрелялся" : "прицел закрыт");
            return false;
        }
        if (aimStage == 0 && now >= aimAt) {
            // Цель могла сдвинуться: берём свежую.
            Location fresh = artyTarget.apply(Arty.block(arty));
            if (fresh != null) artyAim = fresh;
            if (artyAim != null) {
                int x = artyAim.getBlockX() + rnd.nextInt(3) - 1, z = artyAim.getBlockZ() + rnd.nextInt(3) - 1;
                boolean ok = p.performCommand("shoot " + x + " " + z);
                log.accept(name + " артиллерия: залп по " + x + "," + z + (ok ? "" : " (не вышло)"));
                if (ok) mgr.teamSay(p, BotChatter.Topic.T_CALLOUT, 0.3);
            }
            aimStage = 1;
            aimAt = now + 10 + rnd.nextInt(15);
        } else if (aimStage == 1 && now >= aimAt) {
            p.performCommand("artillery exit");
            aimStage = 2;
            aimAt = now + 20;
        } else if (aimStage == 2 && now >= aimAt) {
            p.performCommand("artillery exit");
            aimAt = now + 40;
        }
        if (now - since > 20 * 10) { p.performCommand("artillery exit"); }
        return true;
    }

    // =====================================================================  рефлексия: артиллерия

    /** Артиллерия MilitaryCraft (weapons/artillery) через её ArtilleryManager. */
    static final class Arty {
        private Arty() {}

        private static Object manager;
        private static long managerAt;
        private static final Map<String, Method> M = new HashMap<String, Method>();

        static Object manager() {
            long t = System.currentTimeMillis();
            if (manager != null && t - managerAt < 60_000) return manager;
            manager = null;
            managerAt = t;
            try {
                for (HandlerList hl : HandlerList.getHandlerLists()) {
                    for (RegisteredListener rl : hl.getRegisteredListeners()) {
                        Listener l = rl.getListener();
                        if (!l.getClass().getName().endsWith("artillery.ArtilleryListener")) continue;
                        Field f = l.getClass().getDeclaredField("manager");
                        f.setAccessible(true);
                        manager = f.get(l);
                        return manager;
                    }
                }
            } catch (Throwable ignored) {}
            return null;
        }

        static boolean available() { return manager() != null; }

        private static Object call(Object o, String m, Class<?>[] types, Object... args) {
            if (o == null) return null;
            try {
                String key = o.getClass().getName() + "#" + m + "/" + types.length;
                Method mm = M.get(key);
                if (mm == null) {
                    mm = o.getClass().getDeclaredMethod(m, types);
                    mm.setAccessible(true);
                    M.put(key, mm);
                }
                return mm.invoke(o, args);
            } catch (Throwable t) {
                return null;
            }
        }

        private static final Class<?>[] NONE = new Class<?>[0];

        @SuppressWarnings("unchecked")
        static Collection<Object> all() {
            Object r = call(manager(), "all", NONE);
            return r instanceof Collection ? (Collection<Object>) r : Collections.emptyList();
        }

        static Location block(Object a) {
            Object w = call(a, "world", NONE);
            Object x = call(a, "x", NONE), y = call(a, "y", NONE), z = call(a, "z", NONE);
            if (!(w instanceof World) || x == null) return null;
            return new Location((World) w, (Integer) x, (Integer) y, (Integer) z);
        }

        static int ammo(Object a) {
            Object r = call(a, "ammo", NONE);
            return r instanceof Integer ? (Integer) r : 0;
        }

        static long lastShot(Object a) {
            Object r = call(a, "lastShotMillis", NONE);
            return r instanceof Long ? (Long) r : 0L;
        }

        static boolean operational(Object a) {
            Object r = call(manager(), "operational", new Class<?>[]{a.getClass()}, a);
            return r instanceof Boolean && (Boolean) r;
        }

        static boolean busy(Object a) {
            return call(a, "operator", NONE) != null;
        }

        static boolean canPlace(Location l, float yaw) {
            Object r = call(manager(), "canPlace", new Class<?>[]{Location.class, float.class}, l, yaw);
            return r instanceof Boolean && (Boolean) r;
        }

        /** Готовая установка рядом: целая, с залпами, остыла, никто не за ней. */
        static Object ready(Player p, double r) {
            Object best = null;
            double bd = r * r;
            long t = System.currentTimeMillis();
            for (Object a : all()) {
                Location b = block(a);
                if (b == null || !b.getWorld().equals(p.getWorld())) continue;
                double d = b.distanceSquared(p.getLocation());
                if (d >= bd || ammo(a) <= 0 || busy(a) || t - lastShot(a) < 121_000 || !operational(a)) continue;
                bd = d;
                best = a;
            }
            return best;
        }

        static Object near(Player p, double r) {
            for (Object a : all()) {
                Location b = block(a);
                if (b != null && b.getWorld().equals(p.getWorld()) && b.distanceSquared(p.getLocation()) < r * r) return a;
            }
            return null;
        }

        /**
         * Снаряды в полёте: {x, y, z, тиков до падения} для каждого. Падение видно и слышно
         * (светящийся снаряд со свистом), поэтому бот узнаёт место за пару секунд.
         */
        static List<double[]> shells(World w) {
            List<double[]> out = new ArrayList<double[]>();
            Object m = manager();
            if (m == null) return out;
            try {
                Field bf = m.getClass().getDeclaredField("ballistics");
                bf.setAccessible(true);
                Object bal = bf.get(m);
                Field sf = bal.getClass().getDeclaredField("activeShells");
                sf.setAccessible(true);
                Collection<?> set = (Collection<?>) sf.get(bal);
                for (Object s : new ArrayList<Object>(set)) {
                    Field pf = s.getClass().getDeclaredField("plan");
                    pf.setAccessible(true);
                    Object plan = pf.get(s);
                    Field tf = s.getClass().getDeclaredField("tick");
                    tf.setAccessible(true);
                    int tick = tf.getInt(s);
                    Location impact = (Location) call(plan, "impact", NONE);
                    Object ft = call(plan, "flightTicks", NONE);
                    if (impact == null || !(ft instanceof Integer) || !w.equals(impact.getWorld())) continue;
                    out.add(new double[]{impact.getX(), impact.getY(), impact.getZ(), (Integer) ft - tick});
                }
            } catch (Throwable ignored) {}
            return out;
        }
    }

    /** Бомбы дирижабля в полёте (блок угля с тегом airshipcraft_entity) рядом с точкой. */
    static List<Entity> shipBombs(Location at, double r) {
        List<Entity> out = new ArrayList<Entity>();
        for (Entity e : at.getWorld().getNearbyEntities(at, r, 60, r)) {
            if (!(e instanceof org.bukkit.entity.BlockDisplay)) continue;
            if (((org.bukkit.entity.BlockDisplay) e).getBlock().getMaterial() != org.bukkit.Material.COAL_BLOCK) continue;
            if (!e.getScoreboardTags().contains("airshipcraft_entity") || partId(e) != null) continue;
            out.add(e);
        }
        return out;
    }

}
