package me.bibo.militarycraft.gear.warkit.weapon;

import java.lang.reflect.Array;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.logging.Level;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.entity.Player;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;
import org.bukkit.util.Vector;

/**
 * Запрет ставить предметы MilitaryCraft в чужих приватах.
 * Вызывается из вставок в байткод (PatchProt): стенка-бойница, лопата-окоп, пулемёт, колючка,
 * турель, C4, мины, растяжка, техника, ПВО, ТЦК-бус, артиллерия.
 * Если стоит WorldGuard, спрашивает его напрямую (testBuild, обход по праву bypass).
 * Без WorldGuard шлёт пробное BlockPlaceEvent: его отменит любой плагин приватов.
 * Возвращает true, когда ставить нельзя.
 */
public final class ProtGuard {
    private ProtGuard() {}

    private static final Map<UUID, Long> lastMsg = new HashMap<>();
    private static boolean wgReady, wgBroken;
    private static Method mCreateQuery, mTestBuild, mAdaptLoc, mAdaptWorld, mWrap, mHasBypass, mSession, mContainer;
    private static Object wgPlatform, wgPlugin, noFlags;
    private static final ItemStack PROBE = new ItemStack(Material.STONE);

    /** Пулемёт, колючка, турель: точка установки. */
    public static boolean at(Player p, Location loc) {
        if (p == null || loc == null) return false;
        Block b = loc.getBlock();
        return deny(p, b, b.getRelative(BlockFace.UP));
    }

    /** C4, мина, растяжка: блок, к которому крепится, и клетка перед ним. */
    public static boolean face(Player p, Block b, BlockFace f) {
        if (p == null || b == null) return false;
        return deny(p, b, f == null ? b : b.getRelative(f));
    }

    /** Стенка-бойница: встаёт перед игроком по сторонам света. */
    public static boolean wall(Player p) {
        if (p == null) return false;
        Vector fw = cardinal(p), side = new Vector(-fw.getZ(), 0, fw.getX());
        Block base = p.getLocation().getBlock();
        Block[] pts = new Block[15];
        int n = 0;
        for (int d = 0; d <= 2; d++)
            for (int s = -1; s <= 1; s++)
                for (int y = 0; y <= (d == 0 ? 0 : 1); y++)
                    pts[n++] = rel(base, fw, side, d, s, y);
        return deny(p, java.util.Arrays.copyOf(pts, n));
    }

    /** Лопата: окоп копается вперёд до 8 блоков, шириной до 5, вглубь до 3. */
    public static boolean trench(Player p) {
        if (p == null) return false;
        Vector fw = cardinal(p), side = new Vector(-fw.getZ(), 0, fw.getX());
        Block base = p.getLocation().getBlock();
        Block[] pts = new Block[5 * 3 * 3];
        int n = 0;
        for (int d = 0; d <= 8; d += 2)
            for (int s = -2; s <= 2; s += 2)
                for (int y = -2; y <= 0; y++)
                    pts[n++] = rel(base, fw, side, d, s, y);
        return deny(p, pts);
    }

    /**
     * Ставится после проверки «это мой предмет?» в обработчике ПКМ техники и ПВО.
     * Возвращает новое значение проверки: false, если ставить нельзя (обработчик выходит, предмет цел).
     */
    public static boolean item(boolean mine, PlayerInteractEvent e) {
        if (!mine || e == null) return mine;
        Action a = e.getAction();
        if (a != Action.RIGHT_CLICK_BLOCK && a != Action.RIGHT_CLICK_AIR) return mine;
        Player p = e.getPlayer();
        Block c = e.getClickedBlock();
        Block t = c == null ? p.getLocation().getBlock() : c.getRelative(e.getBlockFace());
        if (!deny(p, t)) return true;
        e.setCancelled(true);
        return false;
    }

    private static Block rel(Block base, Vector fw, Vector side, int d, int s, int y) {
        return base.getRelative(fw.getBlockX() * d + side.getBlockX() * s, y, fw.getBlockZ() * d + side.getBlockZ() * s);
    }

    private static Vector cardinal(Player p) {
        float yaw = p.getLocation().getYaw();
        int q = Math.round(((yaw % 360) + 360) % 360 / 90f) & 3;
        switch (q) {
            case 0: return new Vector(0, 0, 1);
            case 1: return new Vector(-1, 0, 0);
            case 2: return new Vector(0, 0, -1);
            default: return new Vector(1, 0, 0);
        }
    }

    private static boolean deny(Player p, Block... blocks) {
        for (Block b : blocks) {
            if (b == null) continue;
            if (!canBuild(p, b)) {
                tell(p);
                return true;
            }
        }
        return false;
    }

    private static void tell(Player p) {
        long now = System.currentTimeMillis();
        Long last = lastMsg.get(p.getUniqueId());
        if (last != null && now - last < 1000) return;
        lastMsg.put(p.getUniqueId(), now);
        if (lastMsg.size() > 500) lastMsg.clear();
        ((net.kyori.adventure.audience.Audience) p).sendActionBar(Component.text("Здесь чужой приват, ставить нельзя", NamedTextColor.RED));
    }

    static boolean canBuild(Player p, Block b) {
        Boolean wg = worldGuard(p, b.getLocation());
        if (wg != null) return wg;
        BlockPlaceEvent probe = new BlockPlaceEvent(b, b.getState(), b.getRelative(BlockFace.DOWN), PROBE, p, true, EquipmentSlot.HAND);
        Bukkit.getPluginManager().callEvent(probe);
        return !probe.isCancelled() && probe.canBuild();
    }

    /** null, если WorldGuard нет или к нему не достучаться. */
    private static Boolean worldGuard(Player p, Location loc) {
        if (wgBroken) return null;
        Plugin wg = Bukkit.getPluginManager().getPlugin("WorldGuard");
        if (wg == null || !wg.isEnabled()) return null;
        try {
            if (!wgReady) initWg(wg);
            Object lp = mWrap.invoke(wgPlugin, p);
            Object session = mSession.invoke(wgPlatform);
            if ((Boolean) mHasBypass.invoke(session, lp, mAdaptWorld.invoke(null, loc.getWorld()))) return true;
            Object query = mCreateQuery.invoke(mContainer.invoke(wgPlatform));
            return (Boolean) mTestBuild.invoke(query, mAdaptLoc.invoke(null, loc), lp, noFlags);
        } catch (Throwable t) {
            wgBroken = true;
            Bukkit.getLogger().log(Level.WARNING, "[MilitaryCraft] ProtGuard: WorldGuard не отвечает, проверяю приваты через BlockPlaceEvent", t);
            return null;
        }
    }

    private static void initWg(Plugin wg) throws Exception {
        ClassLoader cl = wg.getClass().getClassLoader();
        Class<?> cWG = Class.forName("com.sk89q.worldguard.WorldGuard", true, cl);
        Class<?> cPlatform = Class.forName("com.sk89q.worldguard.internal.platform.WorldGuardPlatform", true, cl);
        Class<?> cContainer = Class.forName("com.sk89q.worldguard.protection.regions.RegionContainer", true, cl);
        Class<?> cQuery = Class.forName("com.sk89q.worldguard.protection.regions.RegionQuery", true, cl);
        Class<?> cAssoc = Class.forName("com.sk89q.worldguard.protection.association.RegionAssociable", true, cl);
        Class<?> cFlag = Class.forName("com.sk89q.worldguard.protection.flags.StateFlag", true, cl);
        Class<?> cSession = Class.forName("com.sk89q.worldguard.session.SessionManager", true, cl);
        Class<?> cLocalPlayer = Class.forName("com.sk89q.worldguard.LocalPlayer", true, cl);
        Class<?> cWgPlugin = Class.forName("com.sk89q.worldguard.bukkit.WorldGuardPlugin", true, cl);
        Class<?> cAdapter = Class.forName("com.sk89q.worldedit.bukkit.BukkitAdapter", true, cl);
        Class<?> cWeLoc = Class.forName("com.sk89q.worldedit.util.Location", true, cl);
        Class<?> cWeWorld = Class.forName("com.sk89q.worldedit.world.World", true, cl);
        Object inst = cWG.getMethod("getInstance").invoke(null);
        wgPlatform = cWG.getMethod("getPlatform").invoke(inst);
        mContainer = cPlatform.getMethod("getRegionContainer");
        mSession = cPlatform.getMethod("getSessionManager");
        mCreateQuery = cContainer.getMethod("createQuery");
        noFlags = Array.newInstance(cFlag, 0);
        mTestBuild = cQuery.getMethod("testBuild", cWeLoc, cAssoc, noFlags.getClass());
        mHasBypass = cSession.getMethod("hasBypass", cLocalPlayer, cWeWorld);
        wgPlugin = cWgPlugin.getMethod("inst").invoke(null);
        mWrap = cWgPlugin.getMethod("wrapPlayer", Player.class);
        mAdaptLoc = cAdapter.getMethod("adapt", Location.class);
        mAdaptWorld = cAdapter.getMethod("adapt", org.bukkit.World.class);
        wgReady = true;
        Bukkit.getLogger().info("[MilitaryCraft] ProtGuard: приваты проверяются через WorldGuard");
    }
}
