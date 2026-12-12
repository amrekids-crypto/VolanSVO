package dev.volansvo.svo.managers;

import dev.volansvo.svo.VolanSVO;
import dev.volansvo.svo.maps.MapData;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.HeightMap;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.WorldBorder;
import org.bukkit.block.Block;
import org.bukkit.entity.Player;
import org.bukkit.map.MapCanvas;
import org.bukkit.map.MapRenderer;
import org.bukkit.map.MapView;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * Миникарта СВО: карта-предмет для любой карты с заданными границами. Если её MapView на
 * сервере нет (у Востока карта не выдавалась), создаём новую. Местность рисуем сами по
 * миру-источнику (один раз, потом из кэша на диске), поверх - зону: всё за текущей зоной
 * темнее, её край красный, следующая зона белая.
 */
public final class MiniMap {

    private final VolanSVO plugin;
    /** id карты -> цвета местности 128x128 (null - ещё рисуется). */
    private final Map<Integer, byte[]> terrain = new HashMap<Integer, byte[]>();
    private final Set<Integer> drawing = new HashSet<Integer>();

    public MiniMap(VolanSVO plugin) {
        this.plugin = plugin;
    }

    /** MapView карты (созданная при необходимости) со слоем зоны. null - у карты нет границ миникарты. */
    public MapView ensure(MapData md) {
        if (md == null || !md.hasMapBounds()) return null;
        MapView v = md.hasMapId() ? Bukkit.getMap(md.getMapId()) : null;
        if (v == null) {
            World w = Bukkit.getWorld(md.getSourceWorld());
            if (w == null) w = plugin.getWorldManager().getGameWorld();
            if (w == null) return null;
            v = Bukkit.createMap(w);
            int minX = md.getMapMinX(), maxX = md.getMapMaxX(), minZ = md.getMapMinZ(), maxZ = md.getMapMaxZ();
            v.setCenterX((minX + maxX) / 2);
            v.setCenterZ((minZ + maxZ) / 2);
            int width = Math.max(Math.abs(maxX - minX), Math.abs(maxZ - minZ));
            int scale = 0;
            while ((128 << scale) < width && scale < 4) scale++;
            v.setScale(MapView.Scale.values()[scale]);
            v.setUnlimitedTracking(true);
            int old = md.getMapId();
            md.setMapId(v.getId());
            plugin.getMapManager().save(md);
            plugin.getLogger().info("[СВО] Миникарта для '" + md.getId() + "': карты id=" + old + " на сервере нет, создана id=" + v.getId());
        }
        boolean has = false;
        for (MapRenderer r : v.getRenderers()) if (r instanceof ZoneLayer) has = true;
        if (!has) v.addRenderer(new ZoneLayer(v.getId()));
        loadOrDraw(md, v);
        return v;
    }

    // ===================================================================== местность

    private File cacheFile(MapView v) {
        File dir = new File(plugin.getDataFolder(), "maps");
        dir.mkdirs();
        return new File(dir, "terrain_" + v.getId() + ".bin");
    }

    private void loadOrDraw(MapData md, MapView v) {
        final int id = v.getId();
        if (terrain.containsKey(id) || drawing.contains(id)) return;
        File f = cacheFile(v);
        if (f.isFile()) {
            try {
                ByteBuffer b = ByteBuffer.wrap(Files.readAllBytes(f.toPath()));
                int cx = b.getInt(), cz = b.getInt(), sc = b.getInt();
                if (cx == v.getCenterX() && cz == v.getCenterZ() && sc == v.getScale().getValue() && b.remaining() == 128 * 128) {
                    byte[] px = new byte[128 * 128];
                    b.get(px);
                    terrain.put(id, px);
                    return;
                }
            } catch (IOException | RuntimeException ignored) {
            }
        }
        World w = Bukkit.getWorld(md.getSourceWorld());
        if (w == null) w = plugin.getWorldManager().getGameWorld();
        if (w == null) return;
        draw(w, v);
    }

    /** Рисует местность: чанки грузятся вне главного потока по 6 штук, читаются в главном. */
    private void draw(final World w, final MapView v) {
        final int id = v.getId();
        drawing.add(id);
        final int scale = 1 << v.getScale().getValue();
        final int cx = v.getCenterX(), cz = v.getCenterZ();
        final int[] height = new int[128 * 128];
        final byte[] base = new byte[128 * 128];   // id цвета карты (без оттенка)
        final byte[] depth = new byte[128 * 128];  // глубина воды
        final ArrayDeque<long[]> todo = new ArrayDeque<long[]>();
        Set<Long> seen = new HashSet<Long>();
        for (int pz = 0; pz < 128; pz++) for (int px = 0; px < 128; px++) {
            int wx = cx + (px - 64) * scale + scale / 2, wz = cz + (pz - 64) * scale + scale / 2;
            long key = ((long) (wx >> 4) << 32) ^ ((wz >> 4) & 0xffffffffL);
            if (seen.add(key)) todo.add(new long[]{wx >> 4, wz >> 4});
        }
        final int total = todo.size();
        plugin.getLogger().info("[СВО] Рисую местность миникарты id=" + id + " (" + total + " чанков, один раз).");
        final int[] inFlight = {0}, done = {0};
        final boolean[] pumping = {false};
        final Runnable[] pump = new Runnable[1];
        pump[0] = () -> {
            // Загруженный чанк отдаётся сразу, внутри вызова: без флага вышла бы рекурсия на тысячи уровней.
            if (pumping[0]) return;
            pumping[0] = true;
            try {
            while (inFlight[0] < 6 && !todo.isEmpty()) {
                long[] c = todo.poll();
                inFlight[0]++;
                w.getChunkAtAsync((int) c[0], (int) c[1], false, (Chunk ch) -> {
                    inFlight[0]--;
                    done[0]++;
                    if (ch != null) sample(w, ch, cx, cz, scale, height, base, depth);
                    if (done[0] == total) finish(v, height, base, depth);
                    else pump[0].run();
                });
            }
            } finally {
                pumping[0] = false;
            }
        };
        pump[0].run();
    }

    private static void sample(World w, Chunk ch, int cx, int cz, int scale, int[] height, byte[] base, byte[] depth) {
        int x0 = ch.getX() << 4, z0 = ch.getZ() << 4;
        for (int bx = x0; bx < x0 + 16; bx++) {
            int px = Math.floorDiv(bx - cx, scale) + 64;
            if (px < 0 || px > 127 || Math.floorMod(bx - cx, scale) != scale / 2 % scale) continue;
            for (int bz = z0; bz < z0 + 16; bz++) {
                int pz = Math.floorDiv(bz - cz, scale) + 64;
                if (pz < 0 || pz > 127 || Math.floorMod(bz - cz, scale) != scale / 2 % scale) continue;
                int i = pz * 128 + px;
                int y = w.getHighestBlockYAt(bx, bz, HeightMap.WORLD_SURFACE);
                Block b = w.getBlockAt(bx, y, bz);
                // Барьеры и стекло лобби над центром - смотрим сквозь них.
                while (y > w.getMinHeight() && (b.getType() == Material.BARRIER || b.getType().isAir()
                        || b.getType().name().endsWith("GLASS") && y > 250)) { y--; b = w.getBlockAt(bx, y, bz); }
                height[i] = y;
                int d = 0;
                if (b.getType() == Material.WATER) {
                    Block u = b;
                    while (d < 12 && u.getType() == Material.WATER) { d++; u = u.getRelative(0, -1, 0); }
                }
                depth[i] = (byte) d;
                try {
                    net.minecraft.world.level.block.state.BlockState st = ((org.bukkit.craftbukkit.block.data.CraftBlockData) b.getBlockData()).getState();
                    net.minecraft.server.level.ServerLevel lvl = ((org.bukkit.craftbukkit.CraftWorld) w).getHandle();
                    base[i] = (byte) st.getMapColor(lvl, new net.minecraft.core.BlockPos(bx, y, bz)).id;
                } catch (Throwable t) {
                    base[i] = (byte) 1;
                }
            }
        }
    }

    /** Оттенки как в ванильной карте: склон к северу светлее/темнее, вода темнее с глубиной. */
    private void finish(MapView v, int[] height, byte[] base, byte[] depth) {
        byte[] out = new byte[128 * 128];
        for (int pz = 0; pz < 128; pz++) for (int px = 0; px < 128; px++) {
            int i = pz * 128 + px;
            int id = base[i] & 0xff;
            if (id == 0) { out[i] = 0; continue; }
            int shade;
            if (depth[i] > 0) {
                int d = depth[i];
                shade = d > 7 ? 0 : d > 3 ? 1 : 2;
                if (d <= 3 && (px + pz) % 2 == 0) shade = 1;
            } else {
                int north = pz > 0 ? height[i - 128] : height[i];
                int diff = height[i] - north;
                shade = diff > 1 ? 2 : diff < -1 ? 0 : 1;
            }
            out[i] = (byte) (id * 4 + shade);
        }
        drawing.remove(v.getId());
        terrain.put(v.getId(), out);
        try {
            ByteBuffer b = ByteBuffer.allocate(12 + out.length);
            b.putInt(v.getCenterX()).putInt(v.getCenterZ()).putInt(v.getScale().getValue()).put(out);
            Files.write(cacheFile(v).toPath(), b.array());
        } catch (IOException e) {
            plugin.getLogger().warning("[СВО] Не сохранил местность миникарты: " + e);
        }
        plugin.getLogger().info("[СВО] Местность миникарты id=" + v.getId() + " готова.");
    }

    // ===================================================================== слой зоны

    private static final byte RED = (byte) (4 * 4 + 2);     // ярко-красный (FIRE)
    private static final byte DARK_RED = (byte) (28 * 4 + 3);
    private static final byte WHITE = (byte) (8 * 4 + 2);   // снег

    private final class ZoneLayer extends MapRenderer {
        private final int id;
        private String drawnKey;
        private int drawnAt = -1000;

        ZoneLayer(int id) {
            super(false);
            this.id = id;
        }

        @Override
        public void render(MapView map, MapCanvas canvas, Player player) {
            int now = Bukkit.getCurrentTick();
            byte[] land = terrain.get(id);
            GameManager gm = plugin.getGameManager();
            World gw = plugin.getWorldManager().getGameWorld();
            boolean game = gm.isGameActive() && gw != null;
            double zx = 0, zz = 0, zs = 0, nx = 0, nz = 0, ns = 0;
            boolean hasNext = false;
            if (game) {
                WorldBorder wb = gw.getWorldBorder();
                zx = wb.getCenter().getX(); zz = wb.getCenter().getZ(); zs = wb.getSize();
                ZoneManager.Stage st = plugin.getZoneManager().next(gm.getCurrentTick());
                if (st != null) { hasNext = true; nx = st.cx; nz = st.cz; ns = st.size; }
            }
            int sc = 1 << map.getScale().getValue();
            String key = (land != null) + "|" + game + "|" + Math.round(zx / sc) + "," + Math.round(zz / sc) + "," + Math.round(zs / sc)
                + "|" + hasNext + "," + Math.round(nx / sc) + "," + Math.round(nz / sc) + "," + Math.round(ns / sc);
            // Перерисовываем, когда зона сдвинулась на пиксель, и раз в 2 секунды (ванильный слой мог измениться).
            if (key.equals(drawnKey) && now - drawnAt < 40) return;
            drawnKey = key;
            drawnAt = now;
            int mcx = map.getCenterX(), mcz = map.getCenterZ();
            double half = zs / 2.0, nhalf = ns / 2.0;
            for (int pz = 0; pz < 128; pz++) {
                double wz = mcz + (pz - 64 + 0.5) * sc;
                for (int px = 0; px < 128; px++) {
                    double wx = mcx + (px - 64 + 0.5) * sc;
                    int i = pz * 128 + px;
                    int c = canvas.getBasePixel(px, pz) & 0xff;
                    boolean mine = false;
                    if (c < 4 && land != null) { c = land[i] & 0xff; mine = true; }
                    if (!game) {
                        canvas.setPixel(px, pz, mine ? (byte) c : (byte) -1);
                        continue;
                    }
                    double ex = Math.abs(wx - zx) - half, ez = Math.abs(wz - zz) - half;
                    double edge = Math.max(ex, ez); // > 0 - за зоной
                    byte out;
                    if (Math.abs(edge) <= sc * 0.6) out = RED;
                    else if (hasNext && Math.abs(Math.max(Math.abs(wx - nx) - nhalf, Math.abs(wz - nz) - nhalf)) <= sc * 0.6
                            && ((px + pz) % 3 != 0 || nhalf < sc * 4)) out = WHITE;
                    else if (edge > 0) out = (px + pz) % 4 == 0 ? DARK_RED : (byte) (c < 4 ? DARK_RED : (c & ~3) | 3);
                    else out = mine ? (byte) c : (byte) -1;
                    canvas.setPixel(px, pz, out);
                }
            }
        }
    }
}
