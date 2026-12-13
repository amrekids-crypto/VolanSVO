package me.bibo.militarycraft.gear.warkit.weapon;

import me.bibo.militarycraft.gear.warkit.SpectatorBlock;
import me.bibo.militarycraft.gear.warkit.WarKitRuntime;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerSwapHandItemsEvent;

/**
 * Подрыв C4 клавишей F (смена рук), патч VolanSVO. Если у игрока стоят заряды, F взрывает их
 * (как присед + 2 прыжка) и не меняет предметы в руках. Без зарядов F работает как обычно.
 * Регистрируется из LauncherTweaks.tick, отдельной вставки в байткод не нужно.
 */
public final class C4Key implements Listener {

    private static boolean registered;
    private final WarKitRuntime rt;

    private C4Key(WarKitRuntime rt) { this.rt = rt; }

    static void register(WarKitRuntime rt) {
        if (registered) return;
        registered = true;
        try {
            Bukkit.getPluginManager().registerEvents(new C4Key(rt), rt.bukkitPlugin());
        } catch (Throwable t) {
            rt.getLogger().warning("C4Key: не удалось зарегистрировать подрыв на F: " + t);
        }
    }

    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onSwap(PlayerSwapHandItemsEvent e) {
        Player p = e.getPlayer();
        ExplosivesManager ex = rt.explosives();
        if (ex == null || !ex.hasCharge(p.getUniqueId())) return;
        e.setCancelled(true);
        if (SpectatorBlock.deny(p)) return;
        ex.detonate(p);
    }
}
