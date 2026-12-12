package dev.volansvo.svo.bots;

import dev.volansvo.svo.VolanSVO;
import dev.volansvo.svo.bots.nms.BotNms;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundAddEntityPacket;
import net.minecraft.network.protocol.game.ClientboundBundlePacket;
import net.minecraft.network.protocol.game.ClientboundSetPlayerTeamPacket;
import net.minecraft.ChatFormatting;
import net.minecraft.world.scores.PlayerTeam;
import net.minecraft.world.scores.Scoreboard;
import net.minecraft.world.scores.Team;
import net.minecraft.network.protocol.game.ClientboundSetEntityDataPacket;
import net.minecraft.network.syncher.EntityDataAccessor;
import net.minecraft.network.syncher.EntityDataSerializer;
import net.minecraft.network.syncher.SynchedEntityData;
import net.minecraft.server.level.ServerPlayer;
import org.bukkit.Bukkit;
import org.bukkit.craftbukkit.entity.CraftEntity;
import org.bukkit.craftbukkit.entity.CraftPlayer;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.scheduler.BukkitRunnable;

import java.lang.reflect.Field;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Подсветка тиммейтов сквозь стены, видимая только своей команде.
 *
 * Свечение - это бит 0x40 в «общих флагах» сущности. Сервер шлёт его всем одинаково,
 * поэтому в канал каждого игрока встроен перехватчик: в пакетах данных тиммейтов этого
 * игрока бит выставляется, остальным игрокам пакеты уходят как есть. Тиммейты остаются
 * подсвеченными и для выбывшего игрока (он наблюдает за своими).
 */
public final class TeamGlow implements Listener {

    private static final String HANDLER = "volansvo_team_glow";
    private static final byte GLOW = 0x40;

    private final VolanSVO plugin;
    private final BotManager bots;
    private final VolanHooks hooks;
    /** зритель -> id сущностей его тиммейтов (читается из потока сети). */
    private final Map<UUID, Set<Integer>> glowFor = new ConcurrentHashMap<UUID, Set<Integer>>();
    /** Команда игрока на эту игру (выбывшему команду не сбрасываем). */
    private final Map<UUID, Integer> teamOf = new HashMap<UUID, Integer>();
    private static EntityDataAccessor<Byte> flagsAccessor;
    private static final String SQUAD = "svosquad";
    private static java.lang.reflect.Constructor<ClientboundSetPlayerTeamPacket> packetCtor;
    /** зритель -> имя его отряда на табло ("" - без отряда). */
    private final Map<UUID, String> squadOf = new ConcurrentHashMap<UUID, String>();
    /** Зрители в идущей игре: им ники чужих команд над головой не показываем. */
    private final Set<UUID> hideTags = ConcurrentHashMap.newKeySet();
    private int tick;

    TeamGlow(VolanSVO plugin, BotManager bots, VolanHooks hooks) {
        this.plugin = plugin;
        this.bots = bots;
        this.hooks = hooks;
        Bukkit.getPluginManager().registerEvents(this, plugin);
        for (Player p : Bukkit.getOnlinePlayers()) install(p);
        new BukkitRunnable() { @Override public void run() { refresh(); } }.runTaskTimer(plugin, 20L, 20L);
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent e) {
        install(e.getPlayer());
    }

    private void install(Player p) {
        if (BotNms.isBot(p)) return;
        try {
            Channel ch = ((CraftPlayer) p).getHandle().connection.connection.channel;
            if (ch == null || ch.pipeline().get(HANDLER) != null || ch.pipeline().get("packet_handler") == null) return;
            final UUID viewer = p.getUniqueId();
            ch.pipeline().addBefore("packet_handler", HANDLER, new ChannelOutboundHandlerAdapter() {
                @Override
                public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) throws Exception {
                    if (msg instanceof ClientboundSetPlayerTeamPacket) msg = squadColor((ClientboundSetPlayerTeamPacket) msg, squadOf.get(viewer), hideTags.contains(viewer));
                    Set<Integer> ids = glowFor.get(viewer);
                    if (ids != null && !ids.isEmpty() && msg instanceof Packet) {
                        msg = transform((Packet<?>) msg, ids);
                        // Тиммейт снова появился у зрителя (вернулся в зону прорисовки, телепорт, возрождение).
                        // В пакете появления флагов нет, если они нулевые, и клиент рисовал его без свечения
                        // до ближайшей переотправки. Шлём флаги сразу.
                        int spawned = spawnedIn((Packet<?>) msg, ids);
                        if (spawned >= 0) {
                            final int sid = spawned;
                            Bukkit.getScheduler().runTask(plugin, () -> resend(viewer, Collections.singleton(sid)));
                        }
                    }
                    super.write(ctx, msg, promise);
                }
            });
        } catch (Throwable t) {
            plugin.getLogger().warning("[Подсветка] не удалось подключиться к " + p.getName() + ": " + t);
        }
    }

    // =====================================================================  поток сети

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static Object transform(Packet<?> pk, Set<Integer> ids) {
        if (pk instanceof ClientboundSetEntityDataPacket) {
            ClientboundSetEntityDataPacket d = (ClientboundSetEntityDataPacket) pk;
            if (!ids.contains(d.id())) return pk;
            List<SynchedEntityData.DataValue<?>> out = null;
            List<SynchedEntityData.DataValue<?>> in = d.packedItems();
            for (int i = 0; i < in.size(); i++) {
                SynchedEntityData.DataValue<?> v = in.get(i);
                if (v.id() == 0 && v.value() instanceof Byte && (((Byte) v.value()) & GLOW) == 0) {
                    if (out == null) out = new ArrayList<SynchedEntityData.DataValue<?>>(in);
                    out.set(i, new SynchedEntityData.DataValue(0, (EntityDataSerializer) v.serializer(), (byte) (((Byte) v.value()) | GLOW)));
                }
            }
            return out == null ? pk : new ClientboundSetEntityDataPacket(d.id(), out);
        }
        if (pk instanceof ClientboundBundlePacket) {
            List<Packet<? super net.minecraft.network.protocol.game.ClientGamePacketListener>> list = new ArrayList();
            boolean changed = false;
            for (Packet<? super net.minecraft.network.protocol.game.ClientGamePacketListener> sub : ((ClientboundBundlePacket) pk).subPackets()) {
                Object t = transform(sub, ids);
                if (t != sub) changed = true;
                list.add((Packet) t);
            }
            return changed ? new ClientboundBundlePacket(list) : pk;
        }
        return pk;
    }

    /**
     * Цвет отряда (зелёный: ник в табе и контур подсветки) виден только самому отряду.
     * Команды svosquad* на общем табло все зелёные, поэтому чужим отрядам цвет сбрасываем.
     * hide: зритель в игре - у всех команд, кроме его отряда, ники над головой скрыты. Иначе
     * игрока, которого чужой плагин перенёс в свою команду (SCore красит свечение через
     * team_ЦВЕТ, табы и т.п.), видно по нику сквозь стены.
     */
    private static Object squadColor(ClientboundSetPlayerTeamPacket pk, String mine, boolean hide) {
        if (pk.getName() == null || pk.getName().equals(mine)) return pk;
        Optional<ClientboundSetPlayerTeamPacket.Parameters> par = pk.getParameters();
        if (par == null || !par.isPresent()) return pk;
        boolean recolor = pk.getName().startsWith(SQUAD) && par.get().getColor() != ChatFormatting.RESET;
        boolean retag = hide && !Team.Visibility.NEVER.name.equals(par.get().getNametagVisibility());
        if (!recolor && !retag) return pk;
        try {
            ClientboundSetPlayerTeamPacket.Parameters o = par.get();
            PlayerTeam t = new PlayerTeam(new Scoreboard(), pk.getName());
            t.setDisplayName(o.getDisplayName());
            t.setPlayerPrefix(o.getPlayerPrefix());
            t.setPlayerSuffix(o.getPlayerSuffix());
            Team.Visibility v = retag ? Team.Visibility.NEVER : Team.Visibility.byName(o.getNametagVisibility());
            if (v != null) t.setNameTagVisibility(v);
            Team.CollisionRule c = Team.CollisionRule.byName(o.getCollisionRule());
            if (c != null) t.setCollisionRule(c);
            t.unpackOptions(o.getOptions());
            t.setColor(recolor ? ChatFormatting.RESET : o.getColor());
            if (packetCtor == null) {
                packetCtor = ClientboundSetPlayerTeamPacket.class.getDeclaredConstructor(String.class, int.class, Optional.class, Collection.class);
                packetCtor.setAccessible(true);
            }
            // ADD (0) несёт и параметры, и игроков; CHANGE (2) только параметры, у него оба getAction пустые
            int method = pk.getTeamAction() == ClientboundSetPlayerTeamPacket.Action.ADD ? 0 : 2;
            return packetCtor.newInstance(pk.getName(), method, Optional.of(new ClientboundSetPlayerTeamPacket.Parameters(t)), pk.getPlayers());
        } catch (Throwable e) {
            return pk;
        }
    }

    /** Свой отряд зрителя поменялся: переслать ему параметры всех отрядов (цвет пересчитается в перехватчике). */
    private void resendSquads(Player viewer) {
        resendTeams(viewer, true);
    }

    /** Переслать параметры команд (squadsOnly - только отрядов), перехватчик перепишет цвет и ники. */
    private void resendTeams(Player viewer, boolean squadsOnly) {
        net.minecraft.world.scores.Scoreboard sb = ((org.bukkit.craftbukkit.scoreboard.CraftScoreboard) viewer.getScoreboard()).getHandle();
        ServerPlayer sp = ((CraftPlayer) viewer).getHandle();
        for (PlayerTeam t : sb.getPlayerTeams()) {
            if (!squadsOnly || t.getName().startsWith(SQUAD)) sp.connection.send(ClientboundSetPlayerTeamPacket.createAddOrModifyPacket(t, false));
        }
    }

    /** id тиммейта, если в пакете (или связке) есть его появление, иначе -1. */
    private static int spawnedIn(Packet<?> pk, Set<Integer> ids) {
        if (pk instanceof ClientboundAddEntityPacket) {
            int id = ((ClientboundAddEntityPacket) pk).getId();
            return ids.contains(id) ? id : -1;
        }
        if (pk instanceof ClientboundBundlePacket) {
            for (Packet<?> sub : ((ClientboundBundlePacket) pk).subPackets()) {
                int id = spawnedIn(sub, ids);
                if (id >= 0) return id;
            }
        }
        return -1;
    }

    // =====================================================================  главный поток

    /** Раз в секунду: кто чьи тиммейты; новым - разослать флаги, ушедшим - убрать свечение. */
    private void refresh() {
        org.bukkit.scoreboard.Scoreboard main = Bukkit.getScoreboardManager().getMainScoreboard();
        for (Player viewer : Bukkit.getOnlinePlayers()) {
            if (BotNms.isBot(viewer)) continue;
            org.bukkit.scoreboard.Team t = main.getEntryTeam(viewer.getName());
            String sq = t != null && t.getName().startsWith(SQUAD) ? t.getName() : "";
            String old = squadOf.put(viewer.getUniqueId(), sq);
            if (!sq.equals(old)) {
                try { resendSquads(viewer); } catch (Throwable e) { plugin.getLogger().warning("[Подсветка] цвет отряда: " + e); }
            }
        }
        boolean running = hooks.gameActive();
        for (Player viewer : Bukkit.getOnlinePlayers()) {
            if (BotNms.isBot(viewer)) continue;
            boolean hide = running && hooks.inGameWorld(viewer);
            boolean was = hide ? !hideTags.add(viewer.getUniqueId()) : hideTags.remove(viewer.getUniqueId());
            if (was != hide) {
                try { resendTeams(viewer, false); } catch (Throwable e) { plugin.getLogger().warning("[Подсветка] ники: " + e); }
            }
        }
        if (!running) {
            if (!glowFor.isEmpty()) {
                Map<UUID, Set<Integer>> old = new HashMap<UUID, Set<Integer>>(glowFor);
                glowFor.clear();
                for (Map.Entry<UUID, Set<Integer>> en : old.entrySet()) resend(en.getKey(), en.getValue());
            }
            teamOf.clear();
            return;
        }
        // Запоминаем команды (у выбывшего потом teamId может сброситься).
        for (Player p : Bukkit.getOnlinePlayers()) {
            int t = hooks.teamIdOf(p.getUniqueId());
            if (t >= 0) teamOf.put(p.getUniqueId(), t);
        }
        for (Player viewer : Bukkit.getOnlinePlayers()) {
            if (BotNms.isBot(viewer)) continue;
            Integer team = teamOf.get(viewer.getUniqueId());
            Set<Integer> now = new HashSet<Integer>();
            if (team != null) {
                for (Player o : viewer.getWorld().getPlayers()) {
                    if (o.equals(viewer) || !team.equals(teamOf.get(o.getUniqueId()))) continue;
                    if (!hooks.inGame(o.getUniqueId())) continue;
                    now.add(o.getEntityId());
                }
            }
            Set<Integer> before = glowFor.get(viewer.getUniqueId());
            if (now.isEmpty()) glowFor.remove(viewer.getUniqueId());
            else glowFor.put(viewer.getUniqueId(), Collections.unmodifiableSet(now));
            Set<Integer> changed = new HashSet<Integer>(now);
            if (before != null) { changed.removeAll(before); Set<Integer> gone = new HashSet<Integer>(before); gone.removeAll(now); changed.addAll(gone); }
            // Раз в 2 секунды - всем подряд (на случай, если клиент что-то пропустил).
            if (++tick % 2 == 0) changed.addAll(now);
            if (!changed.isEmpty()) resend(viewer.getUniqueId(), changed);
        }
    }

    /** Отправить зрителю текущие флаги этих сущностей (перехватчик добавит свечение). */
    private void resend(UUID viewerId, Set<Integer> ids) {
        Player viewer = Bukkit.getPlayer(viewerId);
        if (viewer == null) return;
        EntityDataAccessor<Byte> acc = accessor();
        if (acc == null) return;
        ServerPlayer sp = ((CraftPlayer) viewer).getHandle();
        for (Player o : viewer.getWorld().getPlayers()) {
            if (!ids.contains(o.getEntityId())) continue;
            net.minecraft.world.entity.Entity nms = ((CraftEntity) o).getHandle();
            Byte flags = nms.getEntityData().get(acc);
            List<SynchedEntityData.DataValue<?>> vals = new ArrayList<SynchedEntityData.DataValue<?>>();
            vals.add(SynchedEntityData.DataValue.create(acc, flags));
            sp.connection.send(new ClientboundSetEntityDataPacket(o.getEntityId(), vals));
        }
    }

    @SuppressWarnings("unchecked")
    private static EntityDataAccessor<Byte> accessor() {
        if (flagsAccessor != null) return flagsAccessor;
        try {
            Field f = net.minecraft.world.entity.Entity.class.getDeclaredField("DATA_SHARED_FLAGS_ID");
            f.setAccessible(true);
            flagsAccessor = (EntityDataAccessor<Byte>) f.get(null);
        } catch (Throwable ignored) {}
        return flagsAccessor;
    }
}
