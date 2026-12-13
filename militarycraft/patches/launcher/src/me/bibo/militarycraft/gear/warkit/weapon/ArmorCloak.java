package me.bibo.militarycraft.gear.warkit.weapon;

import io.papermc.paper.event.player.PlayerTrackEntityEvent;
import me.bibo.militarycraft.gear.warkit.WarKitRuntime;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.EntityEquipment;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;

import java.util.EnumMap;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.UUID;

/**
 * Патч VolanSVO: броня игрока (и бота) не видна, пока он сидит в технике MilitaryCraft.
 * Свой DriverCloak у плагина прячет экипировку один раз при посадке, но сервер снова шлёт настоящую
 * броню, когда она меняется (попадание тратит прочность) или когда рядом появляется новый зритель.
 * Здесь каждый тик сверяется экипировка седока: при изменении, при новом зрителе и раз в секунду
 * всем зрителям снова уходит пустая броня. Руки прячутся только у невидимого седока (иначе предмет
 * висел бы в воздухе). При выходе из техники всем отправляется настоящая экипировка.
 * Регистрируется из LauncherTweaks.tick, отдельной вставки в байткод не нужно.
 */
public final class ArmorCloak implements Listener, Runnable {

    private static final EquipmentSlot[] ARMOR = {EquipmentSlot.HEAD, EquipmentSlot.CHEST, EquipmentSlot.LEGS, EquipmentSlot.FEET};
    private static final ItemStack AIR = new ItemStack(Material.AIR);
    private static final double VIEW_SQ = 160 * 160;
    private static boolean registered;

    /** Седок -> состояние скрытия. */
    private final Map<UUID, State> riders = new HashMap<>();
    private long tick;

    private static final class State {
        int hash;
        boolean hands;
        int burst = 3;
    }

    private ArmorCloak() {
    }

    static void register(WarKitRuntime rt) {
        if (registered) return;
        registered = true;
        try {
            ArmorCloak c = new ArmorCloak();
            Bukkit.getPluginManager().registerEvents(c, rt.bukkitPlugin());
            Bukkit.getScheduler().runTaskTimer(rt.bukkitPlugin(), c, 1L, 1L);
        } catch (Throwable t) {
            rt.getLogger().warning("ArmorCloak: не удалось включить скрытие брони в технике: " + t);
        }
    }

    /** Сидит ли игрок в технике MilitaryCraft (смотрим всю цепочку транспорта). */
    static boolean inVehicle(Player p) {
        Entity v = p.getVehicle();
        for (int i = 0; v != null && i < 6; i++, v = v.getVehicle()) {
            for (String tag : v.getScoreboardTags()) {
                if (tag.equals("militarycraft") || tag.endsWith("craft_entity")) return true;
            }
            for (org.bukkit.NamespacedKey key : v.getPersistentDataContainer().getKeys()) {
                if (key.getNamespace().equals("militarycraft")) return true;
            }
        }
        return false;
    }

    @Override
    public void run() {
        tick++;
        for (World w : Bukkit.getWorlds()) {
            for (Player p : w.getPlayers()) {
                State s = riders.get(p.getUniqueId());
                boolean in = !p.isDead() && inVehicle(p);
                if (!in) {
                    if (s != null) {
                        riders.remove(p.getUniqueId());
                        show(p);
                    }
                    continue;
                }
                if (s == null) {
                    s = new State();
                    riders.put(p.getUniqueId(), s);
                }
                int h = hash(p);
                boolean hands = p.isInvisible();
                if (h != s.hash || hands != s.hands) {
                    s.hash = h;
                    s.hands = hands;
                    s.burst = Math.max(s.burst, 3);
                }
                if (s.burst > 0 || (tick + (p.getEntityId() & 15)) % 20 == 0) {
                    if (s.burst > 0) s.burst--;
                    hide(p, s.hands);
                }
            }
        }
        // седоки, которые пропали из мира (смена мира, выход) без события
        Iterator<UUID> it = riders.keySet().iterator();
        while (it.hasNext()) {
            Player p = Bukkit.getPlayer(it.next());
            if (p == null || !p.isOnline()) it.remove();
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onTrack(PlayerTrackEntityEvent e) {
        State s = riders.get(e.getEntity().getUniqueId());
        if (s != null) s.burst = Math.max(s.burst, 3);
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        riders.remove(e.getPlayer().getUniqueId());
    }

    private static int hash(Player p) {
        EntityEquipment eq = p.getEquipment();
        int h = 1;
        for (EquipmentSlot slot : ARMOR) {
            ItemStack it = eq.getItem(slot);
            h = h * 31 + (it == null ? 0 : it.hashCode());
        }
        h = h * 31 + eq.getItemInMainHand().hashCode();
        h = h * 31 + eq.getItemInOffHand().hashCode();
        return h;
    }

    private static void hide(Player rider, boolean hands) {
        Map<EquipmentSlot, ItemStack> fake = new EnumMap<>(EquipmentSlot.class);
        for (EquipmentSlot slot : ARMOR) fake.put(slot, AIR);
        if (hands) {
            fake.put(EquipmentSlot.HAND, AIR);
            fake.put(EquipmentSlot.OFF_HAND, AIR);
        }
        send(rider, fake);
    }

    private static void show(Player rider) {
        EntityEquipment eq = rider.getEquipment();
        Map<EquipmentSlot, ItemStack> real = new EnumMap<>(EquipmentSlot.class);
        for (EquipmentSlot slot : ARMOR) real.put(slot, eq.getItem(slot));
        if (!rider.isInvisible()) {
            real.put(EquipmentSlot.HAND, eq.getItemInMainHand());
            real.put(EquipmentSlot.OFF_HAND, eq.getItemInOffHand());
        }
        send(rider, real);
    }

    private static void send(Player rider, Map<EquipmentSlot, ItemStack> items) {
        for (Player viewer : rider.getWorld().getPlayers()) {
            if (viewer == rider || !viewer.isOnline()) continue;
            if (viewer.getLocation().distanceSquared(rider.getLocation()) > VIEW_SQ) continue;
            try {
                viewer.sendEquipmentChange(rider, items);
            } catch (Throwable ignored) {
                // фейковое соединение бота и т.п.
            }
        }
    }
}
