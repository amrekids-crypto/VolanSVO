package dev.volansvo.svo.managers;

import dev.volansvo.svo.VolanSVO;
import org.bukkit.ChatColor;
import org.bukkit.World;
import org.bukkit.WorldBorder;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * Зона как в Фортнайте: сужение идёт стадиями. В начале стадии на миникарте появляется
 * следующая зона (целиком внутри текущей, со случайным сдвигом), какое-то время зона стоит,
 * потом сжимается, и её центр плавно едет к центру следующей. Окно сужения и итоговый
 * размер те же, что у старого расписания (GameManager.baseZoneSchedule).
 */
public final class ZoneManager {

    /** Стадия: до какого квадрата сжимается зона и когда (тики обратного отсчёта игры). */
    public static final class Stage {
        public int holdTick;    // зона стоит, следующая уже видна на карте
        public int shrinkTick;  // начало сужения
        public int endTick;     // конец сужения
        public double fromX, fromZ, fromSize;
        public double cx, cz, size;
    }

    private static final int STAGES = 5;
    /** Доля стадии, когда зона стоит (остальное - едет). */
    private static final double HOLD = 0.35;

    private final VolanSVO plugin;
    private final List<Stage> stages = new ArrayList<Stage>();
    private boolean active;
    private final Random rng = new Random();

    public ZoneManager(VolanSVO plugin) {
        this.plugin = plugin;
    }

    public boolean isActive() { return active; }

    public List<Stage> stages() { return stages; }

    public void stop() {
        active = false;
        stages.clear();
    }

    /**
     * Расписать стадии на игру. base - старое расписание {тик начала, на сколько сжимается,
     * секунд едет}: из него берём начало первого сужения, конец последнего и итоговый размер.
     */
    public void plan(World w, double cx, double cz, double size, long[][] base, int timerTicks) {
        stop();
        if (w == null || base == null || base.length == 0) return;
        long start = -1, end = Long.MAX_VALUE, amount = 0;
        for (long[] ph : base) {
            if (ph[0] > timerTicks) continue;
            if (ph[0] > start) { start = ph[0]; amount = ph[1]; }
            end = Math.min(end, ph[0] - ph[2] * 20);
        }
        if (start < 0) return;
        end = Math.max(0, end);
        if (start - end < 20 * 60) return;
        double finalSize = Math.max(16, size - amount);
        long per = (start - end) / STAGES;
        double px = cx, pz = cz, ps = size;
        for (int i = 1; i <= STAGES; i++) {
            Stage st = new Stage();
            st.holdTick = (int) (start - (i - 1) * per);
            st.shrinkTick = (int) (st.holdTick - per * HOLD);
            st.endTick = (int) (start - i * per);
            st.size = i == STAGES ? finalSize : size * Math.pow(finalSize / size, i / (double) STAGES);
            // Новый квадрат целиком внутри старого: центр сдвигается не дальше половины разницы.
            double room = (ps - st.size) / 2.0 * 0.85;
            st.cx = px + (rng.nextDouble() * 2 - 1) * room;
            st.cz = pz + (rng.nextDouble() * 2 - 1) * room;
            st.fromX = px; st.fromZ = pz; st.fromSize = ps;
            stages.add(st);
            px = st.cx; pz = st.cz; ps = st.size;
        }
        active = true;
        plugin.getLogger().info("[СВО] Зона: " + STAGES + " стадий, сужение с " + (start / 20) + " до " + (end / 20)
            + " с до конца, итог " + (int) finalSize + " блоков.");
    }

    /** Каждый тик игры (cur - тик обратного отсчёта). */
    public void tick(World w, int cur) {
        if (!active || w == null) return;
        WorldBorder wb = w.getWorldBorder();
        for (int i = 0; i < stages.size(); i++) {
            Stage st = stages.get(i);
            if (cur == st.holdTick) {
                int secs = (st.holdTick - st.shrinkTick) / 20;
                broadcast(ChatColor.AQUA + (i == 0 ? "Зона скоро начнёт сужаться: " : "Новая зона: ")
                    + ChatColor.WHITE + "отмечена на карте белым, сужение через " + secs + " с.");
            }
            if (cur == st.shrinkTick) {
                wb.setSize(st.size, Math.max(1, (st.shrinkTick - st.endTick) / 20));
                broadcast(ChatColor.AQUA + (i == stages.size() - 1 ? "Зона сужается в последний раз!" : "Зона сужается и смещается!"));
            }
            if (cur <= st.shrinkTick && cur > st.endTick) {
                double f = (st.shrinkTick - cur) / (double) (st.shrinkTick - st.endTick);
                wb.setCenter(st.fromX + (st.cx - st.fromX) * f, st.fromZ + (st.cz - st.fromZ) * f);
            } else if (cur == st.endTick) {
                wb.setCenter(st.cx, st.cz);
            }
        }
    }

    private void broadcast(String msg) {
        World gw = plugin.getWorldManager().getGameWorld();
        if (gw == null) return;
        for (Player p : gw.getPlayers()) p.sendMessage(msg);
    }

    /** Стадия, к которой сейчас всё идёт (её зона нарисована на карте), или null. */
    public Stage next(int cur) {
        if (!active) return null;
        for (Stage st : stages) if (cur > st.endTick && cur <= st.holdTick) return st;
        return null;
    }

    /** Зона по плану в момент cur: {центр x, центр z, размер}. */
    public double[] at(int cur) {
        if (!active || stages.isEmpty()) return null;
        Stage first = stages.get(0);
        if (cur > first.holdTick) return new double[]{first.fromX, first.fromZ, first.fromSize};
        for (Stage st : stages) {
            if (cur > st.shrinkTick) return new double[]{st.fromX, st.fromZ, st.fromSize};
            if (cur > st.endTick) {
                double f = (st.shrinkTick - cur) / (double) (st.shrinkTick - st.endTick);
                return new double[]{st.fromX + (st.cx - st.fromX) * f, st.fromZ + (st.cz - st.fromZ) * f,
                    st.fromSize + (st.size - st.fromSize) * f};
            }
        }
        Stage last = stages.get(stages.size() - 1);
        return new double[]{last.cx, last.cz, last.size};
    }

    /**
     * Через сколько секунд точка окажется за зоной, если считать только то, что игрок видит
     * на карте (текущая и следующая зона). MAX_VALUE - до конца видимой стадии не накроет.
     */
    public double secondsUntilOutside(double x, double z, int cur) {
        Stage st = next(cur);
        if (st == null) return Double.MAX_VALUE;
        for (int t = cur; t >= st.endTick; t -= 10) {
            double[] zn = at(t);
            if (zn == null) break;
            double half = zn[2] / 2.0;
            if (Math.abs(x - zn[0]) > half || Math.abs(z - zn[1]) > half) return (cur - t) / 20.0;
        }
        return Double.MAX_VALUE;
    }

    /** Для ботов: {тик начала сужения, на сколько сжимается, секунд} по стадиям. */
    public long[][] asSchedule() {
        long[][] r = new long[stages.size()][];
        for (int i = 0; i < stages.size(); i++) {
            Stage st = stages.get(i);
            r[i] = new long[]{st.shrinkTick, Math.round(st.fromSize - st.size), Math.max(1, (st.shrinkTick - st.endTick) / 20)};
        }
        return r;
    }
}
