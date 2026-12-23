package dev.volansvo.svo;

import dev.volansvo.svo.commands.*;
import dev.volansvo.svo.listeners.*;
import dev.volansvo.svo.managers.*;
import dev.volansvo.svo.maps.MapManager;
import org.bukkit.plugin.java.JavaPlugin;

public class VolanSVO extends JavaPlugin {

    private static VolanSVO instance;

    private GameManager gameManager;
    private WorldManager worldManager;
    private LootManager lootManager;
    private AirdropManager airdropManager;
    private StatsManager statsManager;
    private WardenManager wardenManager;
    private BossbarManager bossbarManager;
    private MapManager mapManager;
    private dev.volansvo.svo.managers.ZoneManager zoneManager;
    private dev.volansvo.svo.managers.MiniMap miniMap;
    private ChaosManager chaosManager;
    private dev.volansvo.svo.bots.BotManager botManager;

    @Override
    public void onEnable() {
        instance = this;
        saveDefaultConfig();

        worldManager   = new WorldManager(this);
        mapManager     = new MapManager(this);
        statsManager   = new StatsManager(this);
        bossbarManager = new BossbarManager(this);
        lootManager    = new LootManager(this);
        airdropManager = new AirdropManager(this);
        wardenManager  = new WardenManager(this);
        chaosManager   = new ChaosManager(this);
        zoneManager    = new dev.volansvo.svo.managers.ZoneManager(this);
        miniMap        = new dev.volansvo.svo.managers.MiniMap(this);
        gameManager    = new GameManager(this);
        botManager     = new dev.volansvo.svo.bots.BotManager(this);
        // Через минуту после запуска: миникарты всех карт (создать недостающие, нарисовать
        // местность в кэш), чтобы на старте игры это уже было готово.
        getServer().getScheduler().runTaskLater(this, () -> {
            for (dev.volansvo.svo.maps.MapData md : mapManager.getAll().values()) {
                if (md.getSourceWorld() == null || getServer().getWorld(md.getSourceWorld()) == null) continue;
                try { miniMap.ensure(md); } catch (Throwable t) { getLogger().warning("[СВО] Миникарта " + md.getId() + ": " + t); }
            }
        }, 20L * 60);

        getCommand("svolobby").setExecutor(new StartSvoCommand(this));
        PlaySvoCommand playCmd = new PlaySvoCommand(this);
        getCommand("svoplay").setExecutor(playCmd);
        getCommand("svoplay").setTabCompleter(playCmd);
        getCommand("svostats").setExecutor(new SvoStatsCommand(this));
        LaunchSvoCommand launchCmd = new LaunchSvoCommand(this);
        getCommand("svolaunch").setExecutor(launchCmd);
        getCommand("svolaunch").setTabCompleter(launchCmd);
        getCommand("svovote").setExecutor(new SvoVoteCommand(this));
        getCommand("svowatch").setExecutor(new SvoWatchCommand(this));
        SvoTeamCommand teamCmd = new SvoTeamCommand(this);
        getCommand("svoteam").setExecutor(teamCmd);
        getCommand("svoteam").setTabCompleter(teamCmd);

        RazboiCommand razboiCmd = new RazboiCommand(this);
        getCommand("asvorazboi").setExecutor(razboiCmd);
        getCommand("asvorazboi").setTabCompleter(razboiCmd);
        getCommand("asvostop").setExecutor(new SvoStopCommand(this));
        YanykCommand yanykCmd = new YanykCommand(this);
        getCommand("asvoyanyk").setExecutor(yanykCmd);
        getCommand("asvoyanyk").setTabCompleter(yanykCmd);
        TpToLobbyStandCommand lobbyStandCmd = new TpToLobbyStandCommand(this);
        getCommand("asvotptolobbyst").setExecutor(lobbyStandCmd);
        getCommand("asvotptolobbyst").setTabCompleter(lobbyStandCmd);

        AsvoMapCommand mapCmd = new AsvoMapCommand(this);
        getCommand("asvonew").setExecutor(mapCmd);
        getCommand("asvonew").setTabCompleter(mapCmd);
        getCommand("asvomap").setExecutor(mapCmd);
        getCommand("asvomap").setTabCompleter(mapCmd);

        getCommand("asvobot").setExecutor(new dev.volansvo.svo.bots.BotCommand(this));

        getServer().getPluginManager().registerEvents(new PlayerListener(this), this);
        getServer().getPluginManager().registerEvents(new DeathListener(this), this);
        getServer().getPluginManager().registerEvents(new EntityListener(this), this);
        getServer().getPluginManager().registerEvents(new CommandListener(this), this);
        getServer().getPluginManager().registerEvents(lootManager, this);
        getServer().getPluginManager().registerEvents(new dev.volansvo.svo.listeners.AllahRiftListener(this), this);

        gameManager.ensureScoreboards();
        // Отключаем паузу сервера при отсутствии игроков (иначе таймер замирает).
        new ServerConfigPatcher(this).disablePauseWhenEmpty();
        // Очистка после краша/рестарта: сброс состояния, тегов, IsGameSvo, активной карты.
        gameManager.startupCleanup();
        gameManager.startGlobalWatcher();
        // Дрон-бомбила: стойка «ДРОН» за игроком, конец полёта при влёте в блок.
        dev.volansvo.svo.managers.BombDroneGuard droneGuard = new dev.volansvo.svo.managers.BombDroneGuard(this);
        droneGuard.runTaskTimer(this, 1L, 1L);
        getServer().getPluginManager().registerEvents(droneGuard, this);
        // Дрон-самонаводка: полёт ведёт плагин (цикл в самом предмете ронял тик).
        miniDrones = new dev.volansvo.svo.managers.MiniDroneDriver(this);
        miniDrones.runTaskTimer(this, 1L, 1L);
        getCommand("asvominidrone").setExecutor(miniDrones);
        rocketDriver = new dev.volansvo.svo.managers.RocketDriver();
        rocketDriver.runTaskTimer(this, 1L, 1L);
        getCommand("asvorocket").setExecutor(rocketDriver);
        // Рендер BlueMap на время раунда стоит на паузе.
        blueMapPause = new BlueMapPause(this);
        getServer().getScheduler().runTaskTimer(this, blueMapPause, 20L, 20L);
        getLogger().info("VolanSVO enabled.");
    }

    @Override
    public void onDisable() {
        // Каждый шаг отдельно: ошибка в одном не должна помешать сохранить статистику и знания ботов.
        try { if (miniDrones != null) miniDrones.shutdown(); } catch (Throwable t) { getLogger().warning("shutdown drones: " + t); }
        try { if (rocketDriver != null) rocketDriver.shutdown(); } catch (Throwable t) { getLogger().warning("shutdown rockets: " + t); }
        try { if (gameManager != null) gameManager.forceStop(); } catch (Throwable t) { getLogger().warning("shutdown game: " + t); }
        try { if (blueMapPause != null) blueMapPause.shutdown(); } catch (Throwable t) { getLogger().warning("shutdown bluemap: " + t); }
        try { if (botManager != null) botManager.shutdown(); } catch (Throwable t) { getLogger().warning("shutdown bots: " + t); }
        try { if (bossbarManager != null) bossbarManager.cleanup(); } catch (Throwable t) { getLogger().warning("shutdown bossbars: " + t); }
        try { if (statsManager != null) statsManager.saveAll(); } catch (Throwable t) { getLogger().warning("shutdown stats: " + t); }
        getLogger().info("VolanSVO disabled.");
    }

    private dev.volansvo.svo.managers.MiniDroneDriver miniDrones;
    private dev.volansvo.svo.managers.RocketDriver rocketDriver;
    private BlueMapPause blueMapPause;

    public static VolanSVO getInstance() { return instance; }

    public GameManager getGameManager()       { return gameManager; }
    public WorldManager getWorldManager()     { return worldManager; }
    public LootManager getLootManager()       { return lootManager; }
    public AirdropManager getAirdropManager() { return airdropManager; }
    public StatsManager getStatsManager()     { return statsManager; }
    public WardenManager getWardenManager()   { return wardenManager; }
    public BossbarManager getBossbarManager() { return bossbarManager; }
    public MapManager getMapManager()         { return mapManager; }
    public dev.volansvo.svo.managers.ZoneManager getZoneManager() { return zoneManager; }
    public dev.volansvo.svo.managers.MiniMap getMiniMap()         { return miniMap; }
    public ChaosManager getChaosManager()     { return chaosManager; }
    public dev.volansvo.svo.bots.BotManager getBotManager() { return botManager; }
}
