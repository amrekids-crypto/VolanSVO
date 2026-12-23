package dev.volansvo.svo.listeners;

import dev.volansvo.svo.GameState;
import dev.volansvo.svo.SvoPlayer;
import dev.volansvo.svo.VolanSVO;
import org.bukkit.ChatColor;
import org.bukkit.entity.Player;
import org.bukkit.event.*;
import org.bukkit.event.entity.PlayerDeathEvent;

public class DeathListener implements Listener {

    private final VolanSVO plugin;

    public DeathListener(VolanSVO plugin) {
        this.plugin = plugin;
    }

    @EventHandler(priority = EventPriority.HIGH)
    public void onPlayerDeath(PlayerDeathEvent event) {
        Player player = event.getEntity();
        if (plugin.getGameManager().getState() != GameState.ACTIVE) return;
        if (!plugin.getGameManager().isPlayerInGame(player.getUniqueId())) return;

        Player killer = player.getKiller();
        // Убили не прямым ударом (взрыв, плагинное оружие, дрон, падение после удара) -
        // засчитываем тому, кто бил последним.
        if (killer == null || killer.equals(player)) {
            java.util.UUID last = plugin.getGameManager().recentAttacker(player.getUniqueId());
            killer = last == null ? null : org.bukkit.Bukkit.getPlayer(last);
        }
        if (killer != null && plugin.getGameManager().isPlayerInGame(killer.getUniqueId())) {
            SvoPlayer ksp = plugin.getGameManager().getSvoPlayer(killer.getUniqueId());
            // Убийства ботами, убийства ботов и игры один-на-ботов в постоянную статистику не идут.
            boolean counts = plugin.getGameManager().countsForStats(killer.getUniqueId(), player.getUniqueId());
            if (ksp != null) {
                if (counts) {
                    ksp.recordKill();
                    plugin.getStatsManager().save(ksp);
                } else {
                    ksp.recordRoundKill();
                }
                killer.sendMessage(ChatColor.GOLD + "Убийство! Kills: " + ksp.getRoundKills());
            }
            // +1 к svokills убийце (objective создан в onEnable)
            if (counts) org.bukkit.Bukkit.dispatchCommand(org.bukkit.Bukkit.getConsoleSender(),
                "scoreboard players add " + killer.getName() + " svokills 1");
        }

        event.setDeathMessage(null);

        String victimName = player.getName();
        String msg = ChatColor.RED + victimName + ChatColor.GRAY + " был убит";
        String undead = undeadOwner(player);
        if (undead != null) {
            // добил моб некроманта из VolArtifacts
            msg += ChatColor.GRAY + " нежитью " + ChatColor.YELLOW + undead;
        } else if (killer != null) {
            msg += ChatColor.GRAY + " игроком " + ChatColor.YELLOW + killer.getName();
        }
        plugin.getGameManager().broadcastGame(msg);

        // Если погибший держал ядерную кнопку - она выпадает на землю.
        plugin.getWardenManager().onNukeHolderDeath(player, event.getDrops(), player.getLocation());

        plugin.getGameManager().noteKill(player.getUniqueId(), killer == null ? null : killer.getUniqueId());
        plugin.getGameManager().clearCombatTag(player.getUniqueId());
        plugin.getGameManager().eliminatePlayer(player.getUniqueId(), true);

        // Обновляем сундуки после смерти каждого игрока (если игра ещё идёт)
        plugin.getGameManager().refreshChests();
    }

    private static final org.bukkit.NamespacedKey ALLY_OWNER = new org.bukkit.NamespacedKey("volartifacts", "ally_owner");

    /** Ник некроманта, чей моб (или его стрела) нанёс последний удар, либо null. */
    private static String undeadOwner(Player victim) {
        if (!(victim.getLastDamageCause() instanceof org.bukkit.event.entity.EntityDamageByEntityEvent ev)) return null;
        org.bukkit.entity.Entity d = ev.getDamager();
        if (d instanceof org.bukkit.entity.Projectile pr && pr.getShooter() instanceof org.bukkit.entity.Entity sh) d = sh;
        if (d instanceof Player) return null;
        String s = d.getPersistentDataContainer().get(ALLY_OWNER, org.bukkit.persistence.PersistentDataType.STRING);
        if (s == null) return null;
        try {
            java.util.UUID id = java.util.UUID.fromString(s);
            if (id.equals(victim.getUniqueId())) return null;
            return org.bukkit.Bukkit.getOfflinePlayer(id).getName();
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }
}
