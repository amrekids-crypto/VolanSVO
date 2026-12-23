package dev.volansvo.svo.managers;

import dev.volansvo.svo.GameState;
import dev.volansvo.svo.VolanSVO;
import org.bukkit.plugin.Plugin;

import java.io.File;
import java.io.IOException;
import java.util.Optional;

/**
 * На время раунда останавливает рендер BlueMap, после раунда включает обратно.
 *
 * BlueMap хранит паузу у себя на диске, и она переживает рестарт. Поэтому, пока рендер стоит
 * из-за нас, рядом с конфигом лежит файл-метка: если сервер упал посреди раунда, рендер
 * включится при следующем запуске. Паузу, которую поставил админ, плагин не снимает.
 *
 * API берём рефлексией: BlueMap необязателен и для сборки не нужен.
 */
public class BlueMapPause implements Runnable {

    private final VolanSVO plugin;
    private final File marker;
    /** В этом раунде уже останавливали: если админ включил рендер руками, больше не трогаем. */
    private boolean stoppedThisRound = false;
    private boolean broken = false;

    public BlueMapPause(VolanSVO plugin) {
        this.plugin = plugin;
        this.marker = new File(plugin.getDataFolder(), "bluemap_paused");
    }

    /** Раз в секунду. */
    @Override
    public void run() {
        GameState st = plugin.getGameManager().getState();
        boolean round = st == GameState.STARTING || st == GameState.ACTIVE || st == GameState.ENDING;
        if (!round) stoppedThisRound = false;
        if (broken) return;
        try {
            if (round) pause();
            else resume();
        } catch (Throwable t) {
            broken = true;
            plugin.getLogger().warning("[СВО] BlueMap: управление рендером недоступно: " + t);
        }
    }

    public void shutdown() {
        if (broken) return;
        try { resume(); } catch (Throwable t) { plugin.getLogger().warning("[СВО] BlueMap: " + t); }
    }

    private void pause() throws Exception {
        if (stoppedThisRound) return;
        Object rm = renderManager();
        if (rm == null || !(Boolean) call(rm, "isRunning")) return;
        try {
            marker.createNewFile();
        } catch (IOException e) {
            // Без метки после падения сервера карта осталась бы на паузе навсегда.
            stoppedThisRound = true;
            plugin.getLogger().warning("[СВО] BlueMap не остановлен, метка не записалась: " + e);
            return;
        }
        call(rm, "stop");
        stoppedThisRound = true;
        plugin.getLogger().info("[СВО] BlueMap: рендер на паузе до конца раунда.");
    }

    private void resume() throws Exception {
        if (!marker.exists()) return;
        Object rm = renderManager();
        if (rm == null) return; // BlueMap ещё загружается, попробуем через секунду
        call(rm, "start");
        if (!marker.delete()) throw new IOException("не удалилась метка " + marker);
        plugin.getLogger().info("[СВО] BlueMap: рендер снова включён.");
    }

    /** null = BlueMap не стоит, выключен или ещё не загрузился. */
    private Object renderManager() throws Exception {
        Plugin bm = plugin.getServer().getPluginManager().getPlugin("BlueMap");
        if (bm == null || !bm.isEnabled()) return null;
        Class<?> api = Class.forName("de.bluecolored.bluemap.api.BlueMapAPI", true, bm.getClass().getClassLoader());
        Optional<?> inst = (Optional<?>) api.getMethod("getInstance").invoke(null);
        return inst.isPresent() ? api.getMethod("getRenderManager").invoke(inst.get()) : null;
    }

    private Object call(Object rm, String method) throws Exception {
        // Метод берём у интерфейса API: класс реализации может быть закрытым.
        Class<?> type = Class.forName("de.bluecolored.bluemap.api.RenderManager", true, rm.getClass().getClassLoader());
        return type.getMethod(method).invoke(rm);
    }
}
