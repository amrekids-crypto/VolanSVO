package dev.volansvo.svo.bots;

import dev.volansvo.svo.VolanSVO;
import dev.volansvo.svo.listeners.CommandListener;
import org.bukkit.ChatColor;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;

/** /asvobot list | why <ник> | dump <ник> | show <ник>|off | perf | arena ... | removeall | reload - служебная команда для админа. */
public final class BotCommand implements CommandExecutor {

    private final VolanSVO plugin;

    public BotCommand(VolanSVO plugin) {
        this.plugin = plugin;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command cmd, String label, String[] args) {
        if (!CommandListener.isBuilder(sender)) return true;
        BotManager bm = plugin.getBotManager();
        String sub = args.length == 0 ? "list" : args[0].toLowerCase();
        switch (sub) {
            case "removeall":
                bm.removeAll();
                sender.sendMessage(ChatColor.GREEN + "Все боты удалены.");
                return true;
            case "perf":
                for (String line : bm.perfLines()) sender.sendMessage(ChatColor.GRAY + line);
                return true;
            case "why": {
                if (args.length < 2) { sender.sendMessage(ChatColor.RED + "/asvobot why <ник бота>"); return true; }
                java.util.List<String> notes = bm.notesOf(args[1]);
                if (notes == null) { sender.sendMessage(ChatColor.RED + "Нет такого бота."); return true; }
                for (String line : bm.debugLines()) if (line.startsWith(args[1] + " ") || line.toLowerCase().startsWith(args[1].toLowerCase() + " "))
                    sender.sendMessage(ChatColor.GRAY + line);
                if (notes.isEmpty()) sender.sendMessage(ChatColor.GRAY + "Ничего особенного не было.");
                for (String n : notes) sender.sendMessage(ChatColor.YELLOW + n);
                return true;
            }
            case "dump": {
                if (args.length < 2) { sender.sendMessage(ChatColor.RED + "/asvobot dump <ник бота>"); return true; }
                java.io.File f = bm.dump(args[1], "по команде " + sender.getName());
                sender.sendMessage(f == null ? ChatColor.RED + "Нет такого бота (или файл не записался)."
                    : ChatColor.GREEN + "Журнал: plugins/VolanSVO/bot_dumps/" + f.getName());
                return true;
            }
            case "show": {
                if (!(sender instanceof org.bukkit.entity.Player)) { sender.sendMessage(ChatColor.RED + "Только в игре."); return true; }
                java.util.UUID me = ((org.bukkit.entity.Player) sender).getUniqueId();
                if (args.length < 2 || args[1].equalsIgnoreCase("off")) {
                    bm.watch(me, null);
                    sender.sendMessage(ChatColor.GRAY + "Показ выключен.");
                    return true;
                }
                if (!bm.watch(me, args[1])) { sender.sendMessage(ChatColor.RED + "Нет такого бота."); return true; }
                sender.sendMessage(ChatColor.GREEN + "Искры - путь, белый столб - цель, огонь - где ищет врага, зелёное - позиция в бою.");
                return true;
            }
            case "airdrop": {
                // /asvobot airdrop - сбросить аирдроп сейчас (проверка места падения)
                org.bukkit.World gw = plugin.getWorldManager().getGameWorld();
                if (gw == null || !plugin.getGameManager().isGameActive()) { sender.sendMessage(ChatColor.RED + "Игра не идёт."); return true; }
                plugin.getAirdropManager().triggerAirdrop(gw, new java.util.ArrayList<org.bukkit.entity.Player>(gw.getPlayers()));
                sender.sendMessage(ChatColor.GREEN + "Аирдроп сброшен (место в консоли).");
                return true;
            }
            case "mappng": {
                // /asvobot mappng <игрок> - миникарта глазами игрока в plugins/VolanSVO/minimap.png (проверка слоя зоны)
                org.bukkit.entity.Player who = args.length > 1 ? org.bukkit.Bukkit.getPlayerExact(args[1]) : null;
                dev.volansvo.svo.maps.MapData md = plugin.getMapManager().getActiveMap();
                org.bukkit.map.MapView v = md != null && md.hasMapId() ? org.bukkit.Bukkit.getMap(md.getMapId()) : null;
                if (who == null || v == null) { sender.sendMessage(ChatColor.RED + "Нет игрока или карты."); return true; }
                byte[] buf = ((org.bukkit.craftbukkit.map.CraftMapView) v).render((org.bukkit.craftbukkit.entity.CraftPlayer) who).buffer;
                java.awt.image.BufferedImage img = new java.awt.image.BufferedImage(512, 512, java.awt.image.BufferedImage.TYPE_INT_RGB);
                for (int i = 0; i < buf.length; i++) {
                    java.awt.Color c = buf[i] >= 0 && buf[i] < 4 ? java.awt.Color.LIGHT_GRAY : org.bukkit.map.MapPalette.getColor(buf[i]);
                    for (int k = 0; k < 16; k++) img.setRGB((i % 128) * 4 + k % 4, (i / 128) * 4 + k / 4, c.getRGB());
                }
                try { javax.imageio.ImageIO.write(img, "png", new java.io.File(plugin.getDataFolder(), "minimap.png")); }
                catch (java.io.IOException ex) { sender.sendMessage(ChatColor.RED + ex.toString()); return true; }
                sender.sendMessage(ChatColor.GREEN + "minimap.png, id=" + v.getId());
                return true;
            }
            case "rift": {
                Bot b = args.length > 1 ? bm.byName(args[1]) : null;
                sender.sendMessage(b == null ? ChatColor.RED + "Нет такого бота." : b.forceRift()
                    ? ChatColor.GREEN + "Ставит «Волю Аллаха»." : ChatColor.RED + "Не может (нет предмета, не на земле или некуда ставить).");
                return true;
            }
            case "mount": {
                // /asvobot mount <бот> <x> <z> - ехать верхом в точку, если рядом есть животное (проверка)
                Bot b = args.length > 3 ? bm.byName(args[1]) : null;
                org.bukkit.entity.Player mp = args.length > 3 ? org.bukkit.Bukkit.getPlayerExact(args[1]) : null;
                if (b == null || mp == null) { sender.sendMessage(ChatColor.RED + "/asvobot mount <бот> <x> <z>"); return true; }
                try { b.forceMount(new org.bukkit.Location(mp.getWorld(), Double.parseDouble(args[2]), mp.getLocation().getY(), Double.parseDouble(args[3]))); }
                catch (NumberFormatException e) { sender.sendMessage(ChatColor.RED + "Координаты - числа."); return true; }
                sender.sendMessage(ChatColor.GREEN + "Едет.");
                return true;
            }
            case "intel": {
                // /asvobot intel <бот> <враг> - доклад своего: враг вон там (для проверки техники на стенде)
                Bot b = args.length > 2 ? bm.byName(args[1]) : null;
                org.bukkit.entity.Player e = args.length > 2 ? org.bukkit.Bukkit.getPlayerExact(args[2]) : null;
                if (b == null || e == null) { sender.sendMessage(ChatColor.RED + "Нет такого бота или врага."); return true; }
                b.onCallout(e, e.getLocation(), bm.now());
                sender.sendMessage(ChatColor.GREEN + "Доложено.");
                return true;
            }
            case "blast": {
                // /asvobot blast <бот> [радиус] - зона взрыва в 4 блоках от бота через 5 с (проверка ухода от метеора)
                Bot b = args.length > 1 ? bm.byName(args[1]) : null;
                org.bukkit.entity.Player bp = args.length > 1 ? org.bukkit.Bukkit.getPlayerExact(args[1]) : null;
                if (b == null || bp == null) { sender.sendMessage(ChatColor.RED + "Нет такого бота."); return true; }
                double r = 14;
                try { if (args.length > 2) r = Double.parseDouble(args[2]); } catch (NumberFormatException ignored) {}
                org.bukkit.Location at = bp.getLocation().add(3, 0, 3);
                BlastZones.add(at, r, 5000);
                sender.sendMessage(ChatColor.YELLOW + "Зона " + at.getBlockX() + "," + at.getBlockY() + "," + at.getBlockZ() + " r" + (int) r);
                return true;
            }
            case "pvo": {
                // /asvobot pvo <бот> [smelt] - поставить ПВО сейчас (или сходить пережечь уголь)
                Bot b = args.length > 1 ? bm.byName(args[1]) : null;
                if (b == null) { sender.sendMessage(ChatColor.RED + "Нет такого бота."); return true; }
                String r = b.forcePvo(args.length > 2 && args[2].equalsIgnoreCase("smelt"));
                sender.sendMessage(ChatColor.YELLOW + r);
                return true;
            }
            case "arena": {
                // /asvobot arena <карта> <ботов> [solo|duo|trio] [жизни] [15|30] [chaos]
                if (args.length < 3) {
                    sender.sendMessage(ChatColor.RED + "/asvobot arena <карта> <ботов> [solo|duo|trio] [жизни] [15|30] [chaos]");
                    return true;
                }
                int n;
                try { n = Integer.parseInt(args[2]); } catch (NumberFormatException e) { sender.sendMessage(ChatColor.RED + "Число ботов?"); return true; }
                String mode = args.length > 3 ? args[3].toLowerCase() : "solo";
                int team = mode.startsWith("trio") || mode.equals("3") ? 3 : mode.startsWith("duo") || mode.equals("2") ? 2 : 1;
                int lives = 1, mins = 15;
                try { if (args.length > 4) lives = Integer.parseInt(args[4]); if (args.length > 5) mins = Integer.parseInt(args[5]); }
                catch (NumberFormatException e) { sender.sendMessage(ChatColor.RED + "Жизни и минуты - числа."); return true; }
                boolean chaos = args.length > 6 && args[6].equalsIgnoreCase("chaos");
                String err = plugin.getGameManager().startBotArena(args[1], n, team, lives, mins, chaos);
                sender.sendMessage(err == null ? ChatColor.GREEN + "Арена ботов запускается: " + args[1] + ", ботов " + n
                    + ". Смотреть: /svowatch после старта." : ChatColor.RED + err);
                return true;
            }
            case "reload":
                plugin.reloadConfig();
                bm.reloadSkill();
                sender.sendMessage(ChatColor.GREEN + "Настройки ботов перечитаны (действуют для новых ботов).");
                return true;
            default:
                sender.sendMessage(ChatColor.GOLD + "Ботов: " + bm.count());
                for (String line : bm.debugLines()) sender.sendMessage(ChatColor.GRAY + line);
                return true;
        }
    }
}
