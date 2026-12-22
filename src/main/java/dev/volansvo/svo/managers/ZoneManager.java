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
    /** Доля стадии, когда зона стоит (не дольше 20 секунд), остальное едет. */
    private static final double HOLD = 0.15;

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
            long e = ph[0] - ph[2] * 20;
            if (e >= 0) end = Math.min(end, e); // фаза длиннее остатка игры конец сужения не задаёт
        }
        if (start < 0) return;
        if (end == Long.MAX_VALUE) end = 20 * 120;
        end = Math.max(0, end);
        if (start - end < 20 * 60) return;
        double finalSize = Math.max(16, size - amount);
        // Край должен ползти почти как раньше (0.75 бл/с): шаги размера равные, паузы короткие,
        // центр сдвигается немного. Доли размера вместо шагов давали на первой стадии до 5 бл/с.
        long hold = Math.min(20 * 20, (long) ((start - end) / STAGES * HOLD));
        long move = (start - end - hold * (STAGES - 1)) / STAGES;
        double px = cx, pz = cz, ps = size;
        long t = start;
        for (int i = 1; i <= STAGES; i++) {
            Stage st = new Stage();
            if (i == 1) { // первую зону показываем за полторы минуты до начала сужения
                st.shrinkTick = (int) start;
                st.holdTick = (int) Math.max(start + 1, Math.min(timerTicks - 100, start + 20 * 90));
            } else {
                st.holdTick = (int) t;
                st.shrinkTick = (int) (t - hold);
            }
            st.endTick = (int) (st.shrinkTick - move);
            t = st.endTick;
            st.size = i == STAGES ? finalSize : size + (finalSize - size) * i / STAGES;
            // Новый квадрат целиком внутри старого, сдвиг центра до 40% свободного места.
            double room = (ps - st.size) / 2.0;
            st.cx = px + shift(room);
            st.cz = pz + shift(room);
            st.fromX = px; st.fromZ = pz; st.fromSize = ps;
            stages.add(st);
            px = st.cx; pz = st.cz; ps = st.size;
        }
        active = true;
        plugin.getLogger().info("[СВО] Зона: " + STAGES + " стадий, сужение с " + (start / 20) + " до " + (end / 20)
            + " с до конца, итог " + (int) finalSize
            + " блоков, край едет " + String.format(java.util.Locale.ROOT, "%.2f", maxEdgeSpeed()) + " бл/с самое большее.");
        StringBuilder sb = new StringBuilder();
        for (Stage st : stages) sb.append(String.format(java.util.Locale.ROOT, " [%d->%d с: %.0f,%.0f размер %.0f]",
            st.shrinkTick / 20, st.endTick / 20, st.cx, st.cz, st.size));
        plugin.getLogger().info("[СВО] Стадии зоны (секунд до конца, центр):" + sb);
    }

    /** Самая большая скорость края за всю игру, блоков в секунду. */
    private double maxEdgeSpeed() {
        double v = 0;
        for (Stage st : stages) {
            double d = (st.fromSize - st.size) / 2.0 + Math.max(Math.abs(st.cx - st.fromX), Math.abs(st.cz - st.fromZ));
            v = Math.max(v, d * 20 / Math.max(1, st.shrinkTick - st.endTick));
        }
        return v;
    }

    private double shift(double room) {
        return room * (0.15 + rng.nextDouble() * 0.25) * (rng.nextBoolean() ? 1 : -1);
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
                // Размер едет по настоящим секундам, а центр и игра по тикам: при лагах зона сжималась
                // бы быстрее плана. Раз в секунду сверяем и при расхождении выравниваем.
                if (cur % 20 == 0 && cur != st.shrinkTick) {
                    double want = st.fromSize + (st.size - st.fromSize) * f;
                    if (Math.abs(wb.getSize() - want) > 1.0) {
                        wb.setSize(want);
                        wb.setSize(st.size, Math.max(1, (cur - st.endTick) / 20));
                    }
                }
            } else if (cur == st.endTick) {
                wb.setCenter(st.cx, st.cz);
                wb.setSize(st.size);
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
        double h0 = st.fromSize / 2.0, h1 = st.size / 2.0;
        double f = Math.min(
            Math.min(crossed(x, st.fromX - h0, st.cx - h1), crossed(-x, -(st.fromX + h0), -(st.cx + h1))),
            Math.min(crossed(z, st.fromZ - h0, st.cz - h1), crossed(-z, -(st.fromZ + h0), -(st.cz + h1))));
        if (f > 1) return Double.MAX_VALUE;
        double t = st.shrinkTick - f * (st.shrinkTick - st.endTick);
        return Math.max(0, (cur - t) / 20.0);
    }

    /** Доля пути, на которой край, едущий от a0 к a1 (вправо), пройдёт точку v; больше 1 - не пройдёт. */
    private static double crossed(double v, double a0, double a1) {
        if (v < a0) return 0;
        if (v >= a1 || a1 <= a0) return 2;
        return (v - a0) / (a1 - a0);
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
