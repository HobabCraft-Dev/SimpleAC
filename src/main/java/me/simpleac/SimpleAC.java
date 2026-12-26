package me.simpleac;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.BanEntry;
import org.bukkit.BanList;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityToggleGlideEvent;
import org.bukkit.event.player.*;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.util.BoundingBox;

import java.io.File;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;

public class SimpleAC extends JavaPlugin implements Listener {

    private static final long[] CREATIVE_MINUTES = {30, 60, 180};
    private static final long[] FLY_MINUTES = {1, 5, 20};
    private static final int FLY_LIMIT = 40;     // about 2 seconds in the air without falling
    private static final int CREATIVE_LIMIT = 3; // seconds

    private final Map<UUID, Integer> air = new HashMap<>();
    private final Map<UUID, Integer> creative = new HashMap<>();
    private final Map<UUID, Long> grace = new HashMap<>();
    private YamlConfiguration data;
    private File file;

    @Override
    public void onEnable() {
        getDataFolder().mkdirs();
        file = new File(getDataFolder(), "bans.yml");
        data = YamlConfiguration.loadConfiguration(file);
        getServer().getPluginManager().registerEvents(this, this);
        getServer().getScheduler().runTaskTimer(this, this::checkCreative, 20L, 20L);
    }

    private boolean exempt(Player p) {
        return p.isOp() || p.hasPermission("simpleac.bypass");
    }

    // ---------- creative ----------

    private void checkCreative() {
        for (Player p : List.copyOf(getServer().getOnlinePlayers())) {
            if (exempt(p) || p.getGameMode() != GameMode.CREATIVE) {
                creative.remove(p.getUniqueId());
            } else if (creative.merge(p.getUniqueId(), 1, Integer::sum) >= CREATIVE_LIMIT) {
                p.setGameMode(GameMode.SURVIVAL); // so they don't come back in creative
                punish(p, "creative", CREATIVE_MINUTES);
            }
        }
    }

    // ---------- fly ----------

    // uses movement packets, so a lagging player who sends nothing is never counted
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onMove(PlayerMoveEvent e) {
        if (e instanceof PlayerTeleportEvent) return;
        Player p = e.getPlayer();
        UUID id = p.getUniqueId();
        if (excused(p)) {
            air.remove(id);
            return;
        }
        double dy = e.getTo().getY() - e.getFrom().getY();
        if (supported(p, e.getTo())) {
            air.remove(id);
        } else if (dy < -0.1) {
            air.computeIfPresent(id, (k, v) -> Math.max(0, v - 5)); // falling
        } else if (air.merge(id, 1, Integer::sum) >= FLY_LIMIT) {
            air.remove(id);
            punish(p, "fly", FLY_MINUTES);
        }
    }

    private boolean excused(Player p) {
        if (exempt(p) || p.getAllowFlight() || p.isInsideVehicle() || p.isGliding()
                || p.isRiptiding() || p.isSwimming() || p.isDead()) return true;
        if (p.hasPotionEffect(PotionEffectType.LEVITATION)
                || p.hasPotionEffect(PotionEffectType.SLOW_FALLING)
                || p.hasPotionEffect(PotionEffectType.JUMP_BOOST)) return true;
        return System.currentTimeMillis() < grace.getOrDefault(p.getUniqueId(), 0L);
    }

    // any block or rideable entity close to the player counts as support
    private boolean supported(Player p, Location to) {
        World world = to.getWorld();
        if (!world.isChunkLoaded(to.getBlockX() >> 4, to.getBlockZ() >> 4)) return true;
        BoundingBox box = p.getBoundingBox();
        for (int x = floor(box.getMinX() - 0.3); x <= floor(box.getMaxX() + 0.3); x++)
            for (int z = floor(box.getMinZ() - 0.3); z <= floor(box.getMaxZ() + 0.3); z++)
                for (int y = floor(to.getY() - 1.6); y <= floor(to.getY() + 1.8); y++)
                    if (!world.getBlockAt(x, y, z).getType().isAir()) return true;
        for (Entity near : p.getNearbyEntities(4, 5, 4)) {
            String type = near.getType().name();
            if (type.endsWith("BOAT") || type.endsWith("RAFT") || type.endsWith("MINECART")
                    || type.equals("SHULKER") || type.equals("HAPPY_GHAST")) return true;
        }
        return false;
    }

    private int floor(double v) { return (int) Math.floor(v); }

    // ---------- grace periods (knockback, teleport, etc.) ----------

    private void give(Player p, long seconds) {
        air.remove(p.getUniqueId());
        grace.merge(p.getUniqueId(), System.currentTimeMillis() + seconds * 1000, Math::max);
    }

    @EventHandler public void a(PlayerJoinEvent e) { give(e.getPlayer(), 5); }
    @EventHandler public void b(PlayerTeleportEvent e) { give(e.getPlayer(), 3); }
    @EventHandler public void c(PlayerRespawnEvent e) { give(e.getPlayer(), 3); }
    @EventHandler public void d(PlayerVelocityEvent e) { give(e.getPlayer(), 4); }
    @EventHandler public void f(PlayerGameModeChangeEvent e) { give(e.getPlayer(), 5); }
    @EventHandler public void g(PlayerRiptideEvent e) { give(e.getPlayer(), 5); }
    @EventHandler public void h(EntityDamageEvent e) { if (e.getEntity() instanceof Player p) give(p, 3); }
    @EventHandler public void i(EntityToggleGlideEvent e) { if (e.getEntity() instanceof Player p) give(p, 5); }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        UUID id = e.getPlayer().getUniqueId();
        air.remove(id);
        creative.remove(id);
        grace.remove(id);
    }

    // ---------- bans ----------

    private void punish(Player p, String kind, long[] minutes) {
        String reason = randomReason(kind);
        String key = p.getName().toLowerCase(Locale.ROOT);
        int offences = data.getInt(key + "." + kind, 0);
        long length = minutes[Math.min(offences, minutes.length - 1)];
        synchronized (this) {
            data.set(key + "." + kind, offences + 1);
            data.set(key + ".until", System.currentTimeMillis() + length * 60_000);
            data.set(key + ".reason", reason);
        }
        save();
        getLogger().warning(p.getName() + " banned " + length + " min: " + reason
                + " at " + p.getLocation().toVector());
        p.kick(message(reason, length));
    }

    private Component message(String reason, long minutes) {
        return Component.text(smallCaps(reason) + "\nBanned for " + minutes + " minute(s)", NamedTextColor.RED);
    }

    @EventHandler
    public void onPreLogin(AsyncPlayerPreLoginEvent e) {
        String key = e.getName().toLowerCase(Locale.ROOT);
        long left;
        String reason;
        synchronized (this) {
            left = data.getLong(key + ".until", 0) - System.currentTimeMillis();
            reason = data.getString(key + ".reason", "Banned");
        }
        if (left > 0) {
            e.disallow(AsyncPlayerPreLoginEvent.Result.KICK_BANNED, message(reason, (left + 59_999) / 60_000));
        }
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (command.getName().equalsIgnoreCase("aclist")) {
            listBans(sender);
            return true;
        }
        if (args.length != 1) return false;
        if (command.getName().equalsIgnoreCase("checkban")) {
            checkBan(sender, args[0]);
            return true;
        }
        synchronized (this) {
            data.set(args[0].toLowerCase(Locale.ROOT), null);
        }
        save();
        sender.sendMessage("Unbanned " + args[0]);
        return true;
    }

    private long minutesLeft(String key) {
        long left = data.getLong(key + ".until", 0) - System.currentTimeMillis();
        return left > 0 ? (left + 59_999) / 60_000 : 0;
    }

    // shows anticheat bans and normal server bans (/ban)
    private synchronized void checkBan(CommandSender sender, String name) {
        String key = name.toLowerCase(Locale.ROOT);
        String reason = null;
        if (minutesLeft(key) > 0) {
            reason = data.getString(key + ".reason", "Banned by anticheat");
        } else {
            BanList<?> list = Bukkit.getBanList(BanList.Type.NAME);
            BanEntry<?> entry = list.getBanEntry(name);
            if (entry != null && (entry.getExpiration() == null || entry.getExpiration().after(new Date()))) {
                reason = entry.getReason() == null ? "No reason given" : entry.getReason();
            }
        }
        if (reason != null) {
            sender.sendMessage(Component.text("BANNED! ", NamedTextColor.RED, TextDecoration.BOLD)
                    .append(Component.text(smallCaps(reason), NamedTextColor.WHITE)
                            .decoration(TextDecoration.BOLD, false)));
        } else {
            sender.sendMessage(Component.text("SAFE ", NamedTextColor.GREEN, TextDecoration.BOLD)
                    .append(Component.text(smallCaps("He/she hasn't done anything"), NamedTextColor.WHITE)
                            .decoration(TextDecoration.BOLD, false)));
        }
    }

    private String smallCaps(String text) {
        String small = "ᴀʙᴄᴅᴇꜰɢʜɪᴊᴋʟᴍɴᴏᴘǫʀꜱᴛᴜᴠᴡxʏᴢ";
        StringBuilder out = new StringBuilder();
        for (char c : text.toCharArray()) {
            char lower = Character.toLowerCase(c);
            out.append(lower >= 'a' && lower <= 'z' ? small.charAt(lower - 'a') : c);
        }
        return out.toString();
    }

    private String randomReason(String kind) {
        List<String> options = kind.equals("fly")
                ? List.of("Got banned for flying", "Tried to fly and got banned")
                : List.of("Tried to use creative and got banned", "Used creative and got banned");
        return options.get(ThreadLocalRandom.current().nextInt(options.size()));
    }

    private synchronized void listBans(CommandSender sender) {
        int count = 0;
        for (String key : data.getKeys(false)) {
            long left = minutesLeft(key);
            if (left == 0) continue;
            sender.sendMessage("- " + key + " : " + left + " min (" + data.getString(key + ".reason") + ")");
            count++;
        }
        sender.sendMessage("Total active bans: " + count);
    }

    private synchronized void save() {
        try {
            data.save(file);
        } catch (IOException e) {
            getLogger().severe("Could not save bans.yml: " + e);
        }
    }
}
