package com.empirespierce.deathloot;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

public final class DeathLootPlugin extends JavaPlugin {

    private OwedItemStore store;
    private CombatTracker tracker;
    private LootManager loot;

    private int pickTimeSeconds;
    private boolean autoOpenMenu;
    private boolean offhandPickable;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        readConfig();

        store = new OwedItemStore(this);
        store.load();
        tracker = new CombatTracker(getConfig().getLong("combat-window-seconds", 15) * 1000L);
        loot = new LootManager(this, store);

        getServer().getPluginManager().registerEvents(tracker, this);
        getServer().getPluginManager().registerEvents(loot, this);
        getServer().getPluginManager().registerEvents(new DeathListener(this, tracker, store, loot), this);

        getServer().getScheduler().runTaskTimer(this, () -> {
            loot.tick();
            tracker.prune();
        }, 20L, 20L);

        // Anyone already online (e.g. after /reload) gets back anything they are owed.
        for (Player player : getServer().getOnlinePlayers()) {
            store.deliver(player);
        }
    }

    @Override
    public void onDisable() {
        if (loot != null) {
            loot.finishAll();
        }
        if (store != null) {
            store.save();
        }
    }

    private void readConfig() {
        reloadConfig();
        pickTimeSeconds = Math.max(5, getConfig().getInt("pick-time-seconds", 30));
        autoOpenMenu = getConfig().getBoolean("auto-open-menu", true);
        offhandPickable = getConfig().getBoolean("offhand-pickable", false);
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (args.length >= 1 && sender.hasPermission("epdeathloot.admin")) {
            switch (args[0].toLowerCase(java.util.Locale.ROOT)) {
                case "reload" -> {
                    readConfig();
                    tracker.setWindowMillis(getConfig().getLong("combat-window-seconds", 15) * 1000L);
                    sender.sendMessage(Component.text("EPDeathLoot config reloaded.", NamedTextColor.GREEN));
                    return true;
                }
                case "owed" -> {
                    listOwed(sender);
                    return true;
                }
                case "recover" -> {
                    recover(sender, args);
                    return true;
                }
                default -> { }
            }
        }
        if (!(sender instanceof Player player)) {
            sender.sendMessage("Only players can use /loot.");
            return true;
        }
        if (player.isDead()) {
            return true;
        }
        if (!loot.openNext(player)) {
            player.sendMessage(Component.text("You have nothing to loot right now.", NamedTextColor.GRAY));
        }
        return true;
    }

    /** /loot owed: who has items waiting, and whether that ID is a real player. */
    private void listOwed(CommandSender sender) {
        java.util.Map<java.util.UUID, Integer> summary = store.summary();
        if (summary.isEmpty()) {
            sender.sendMessage(Component.text("Nobody is owed any items.", NamedTextColor.GRAY));
            return;
        }
        sender.sendMessage(Component.text("Items being held:", NamedTextColor.GOLD));
        for (java.util.Map.Entry<java.util.UUID, Integer> entry : summary.entrySet()) {
            org.bukkit.OfflinePlayer player = getServer().getOfflinePlayer(entry.getKey());
            String who = player.hasPlayedBefore() && player.getName() != null
                    ? player.getName()
                    : "not a real player (probably a combat-log NPC)";
            sender.sendMessage(Component.text(" " + entry.getKey() + " - " + entry.getValue() + " item(s) - " + who,
                    NamedTextColor.YELLOW));
        }
        sender.sendMessage(Component.text("Use /loot recover <id> <player> to hand items held under an NPC to its player.",
                NamedTextColor.GRAY));
    }

    /** /loot recover <id> <player>: move items held under one ID (e.g. an NPC's) to a real player. */
    private void recover(CommandSender sender, String[] args) {
        if (args.length != 3) {
            sender.sendMessage(Component.text("Usage: /loot recover <id from /loot owed> <player>", NamedTextColor.RED));
            return;
        }
        java.util.UUID from;
        try {
            from = java.util.UUID.fromString(args[1]);
        } catch (IllegalArgumentException e) {
            sender.sendMessage(Component.text("That isn't a valid ID. Copy it from /loot owed.", NamedTextColor.RED));
            return;
        }
        org.bukkit.OfflinePlayer target = getServer().getOfflinePlayerIfCached(args[2]);
        if (target == null || !target.hasPlayedBefore()) {
            sender.sendMessage(Component.text(args[2] + " has never played on this server.", NamedTextColor.RED));
            return;
        }
        int moved = store.reassign(from, target.getUniqueId());
        if (moved == 0) {
            sender.sendMessage(Component.text("No items are held under that ID.", NamedTextColor.RED));
            return;
        }
        Player online = target.getPlayer();
        if (online != null) {
            store.deliver(online);
        }
        sender.sendMessage(Component.text(moved + " item(s) moved to " + target.getName()
                + (online != null ? " and given to them now." : ". They'll get them next time they're online."),
                NamedTextColor.GREEN));
    }

    int pickTimeSeconds() {
        return pickTimeSeconds;
    }

    boolean autoOpenMenu() {
        return autoOpenMenu;
    }

    boolean offhandPickable() {
        return offhandPickable;
    }
}
