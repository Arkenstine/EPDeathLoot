package com.empirespierce.deathloot;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.inventory.InventoryView;
import org.bukkit.inventory.ItemStack;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/** Runs the killer's pick: menu, timer, giving the item, returning the rest. */
final class LootManager implements Listener {

    private final DeathLootPlugin plugin;
    private final OwedItemStore store;
    /** Open sessions in creation order. */
    private final Map<String, LootSession> sessions = new LinkedHashMap<>();
    /** When each player last joined, for spotting a combat-log plugin's kill-on-rejoin. */
    private final Map<UUID, Long> joinedAt = new java.util.HashMap<>();
    /**
     * After a combat-log NPC death, wait this long after the player is back before
     * returning items, so the combat-log plugin finishes whatever it does on rejoin first.
     */
    private static final long NPC_RETURN_DELAY_TICKS = 60L;

    LootManager(DeathLootPlugin plugin, OwedItemStore store) {
        this.plugin = plugin;
        this.store = store;
    }

    // ------------------------------------------------------------ session start

    /** Called after the victim's pickable items have been put in the store under sessionId (locked). */
    void start(LootSession session, Player killer) {
        sessions.put(session.id, session);
        killer.sendMessage(Component.text()
                .append(Component.text("You killed " + session.victimName + ". You have "
                        + session.secondsLeft + "s to take one item. ", NamedTextColor.GOLD))
                .append(Component.text("[Open loot]", NamedTextColor.YELLOW)
                        .clickEvent(ClickEvent.runCommand("/loot")))
                .build());
        if (plugin.autoOpenMenu()) {
            // Next tick: never open an inventory from inside the death event.
            Bukkit.getScheduler().runTask(plugin, () -> openNext(killer));
        }
    }

    // --------------------------------------------------------------------- menu

    /** Opens the oldest unresolved session for this killer. Returns false if there is none. */
    boolean openNext(Player killer) {
        if (!killer.isOnline() || killer.isDead()) {
            return false;
        }
        for (LootSession session : new ArrayList<>(sessions.values())) {
            if (session.resolved || !session.killer.equals(killer.getUniqueId())) {
                continue;
            }
            Map<Integer, ItemStack> items = store.get(session.victim, session.id);
            if (items == null || items.isEmpty()) {
                finish(session, null);
                continue;
            }
            killer.openInventory(new LootMenu(session, items).getInventory());
            return true;
        }
        return false;
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onClick(InventoryClickEvent event) {
        if (!(event.getView().getTopInventory().getHolder(false) instanceof LootMenu menu)) {
            return;
        }
        // Nothing can be moved in or out of the menu by hand, from either inventory.
        event.setCancelled(true);
        int rawSlot = event.getRawSlot();
        if (rawSlot < 0 || rawSlot >= event.getView().getTopInventory().getSize()) {
            return; // clicked their own inventory or outside the window
        }
        if (!(event.getWhoClicked() instanceof Player killer)) {
            return;
        }
        Integer origin = menu.originFor(rawSlot);
        if (origin == null) {
            return;
        }
        pick(menu.session, killer, origin);
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onDrag(InventoryDragEvent event) {
        if (event.getView().getTopInventory().getHolder(false) instanceof LootMenu) {
            event.setCancelled(true);
        }
    }

    @EventHandler
    public void onClose(InventoryCloseEvent event) {
        if (!(event.getInventory().getHolder(false) instanceof LootMenu menu)) {
            return;
        }
        LootSession session = menu.session;
        if (!session.resolved && event.getPlayer() instanceof Player killer && killer.isOnline()) {
            killer.sendMessage(Component.text()
                    .append(Component.text("Loot menu closed. " + session.secondsLeft + "s left. ", NamedTextColor.GRAY))
                    .append(Component.text("[Reopen]", NamedTextColor.YELLOW).clickEvent(ClickEvent.runCommand("/loot")))
                    .build());
        }
    }

    private void pick(LootSession session, Player killer, int origin) {
        if (session.resolved || !session.killer.equals(killer.getUniqueId())) {
            return;
        }
        // Take it out of the victim's record first, then mark resolved, then give it. No dupes.
        ItemStack item = store.take(session.victim, session.id, origin);
        if (OwedItemStore.isEmpty(item)) {
            return;
        }
        Component itemName = describe(item);
        finish(session, null);
        OwedItemStore.dropAll(killer.getLocation(), killer.getInventory().addItem(item));

        killer.sendMessage(Component.text("You took ", NamedTextColor.GOLD).append(itemName)
                .append(Component.text(" from " + session.victimName + ".", NamedTextColor.GOLD)));
        Player victim = Bukkit.getPlayer(session.victim);
        if (victim != null) {
            victim.sendMessage(Component.text(killer.getName() + " took ", NamedTextColor.RED).append(itemName)
                    .append(Component.text(" from you.", NamedTextColor.RED)));
        }
    }

    // ------------------------------------------------------------ ending a pick

    /**
     * Ends a session: unlocks the victim's record so it is handed back, closes the
     * killer's menu if it is showing this session, and opens their next one.
     */
    void finish(LootSession session, String killerNote) {
        if (session.resolved && !sessions.containsKey(session.id)) {
            return;
        }
        session.resolved = true;
        sessions.remove(session.id);
        store.unlock(session.id);

        Player victim = Bukkit.getPlayer(session.victim);
        if (victim != null && !store.hasStale(session.victim)) {
            // NPC victims are handled by the delayed return scheduled when they join/respawn.
            store.deliver(victim);
        }
        Player killer = Bukkit.getPlayer(session.killer);
        if (killer != null) {
            if (killerNote != null) {
                killer.sendMessage(Component.text(killerNote, NamedTextColor.GRAY));
            }
            // Close next tick: closing inside a click event is not safe.
            Bukkit.getScheduler().runTask(plugin, () -> {
                InventoryView view = killer.getOpenInventory();
                if (view.getTopInventory().getHolder(false) instanceof LootMenu menu && menu.session == session) {
                    killer.closeInventory();
                    if (plugin.autoOpenMenu()) {
                        openNext(killer);
                    }
                }
            });
        }
    }

    /** Called every second. */
    void tick() {
        for (LootSession session : new ArrayList<>(sessions.values())) {
            session.secondsLeft--;
            if (session.secondsLeft <= 0) {
                finish(session, "Time's up. " + session.victimName + " keeps their items.");
                continue;
            }
            Player killer = Bukkit.getPlayer(session.killer);
            if (killer != null) {
                killer.sendActionBar(Component.text("Loot from " + session.victimName + ": "
                        + session.secondsLeft + "s  (/loot)", NamedTextColor.GOLD));
            }
        }
    }

    /** Plugin shutdown: every pick is cancelled and the victims keep their items. */
    void finishAll() {
        for (LootSession session : new ArrayList<>(sessions.values())) {
            session.resolved = true;
            sessions.remove(session.id);
            store.unlock(session.id);
            Player killer = Bukkit.getPlayer(session.killer);
            if (killer != null && killer.getOpenInventory().getTopInventory().getHolder(false) instanceof LootMenu) {
                killer.closeInventory();
            }
            Player victim = Bukkit.getPlayer(session.victim);
            if (victim != null) {
                store.deliver(victim);
            }
        }
    }

    // --------------------------------------------------------- player lifecycle

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        UUID id = event.getPlayer().getUniqueId();
        // A killer who logs off loses their pick.
        for (LootSession session : new ArrayList<>(sessions.values())) {
            if (session.killer.equals(id)) {
                finish(session, null);
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onRespawn(PlayerRespawnEvent event) {
        Player player = event.getPlayer();
        long delay = store.hasStale(player.getUniqueId()) ? NPC_RETURN_DELAY_TICKS : 1L;
        Bukkit.getScheduler().runTaskLater(plugin, () -> store.deliver(player), delay);
        // A killer who died in the same fight can still pick after respawning.
        Bukkit.getScheduler().runTask(plugin, () -> {
            if (plugin.autoOpenMenu()) {
                openNext(player);
            }
        });
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        joinedAt.put(player.getUniqueId(), System.currentTimeMillis());
        long delay = store.hasStale(player.getUniqueId()) ? NPC_RETURN_DELAY_TICKS : 20L;
        Bukkit.getScheduler().runTaskLater(plugin, () -> store.deliver(player), delay);
    }

    boolean joinedWithin(UUID player, long millis) {
        Long time = joinedAt.get(player);
        return time != null && System.currentTimeMillis() - time <= millis;
    }

    static Component describe(ItemStack item) {
        Component name = item.displayName();
        return item.getAmount() > 1
                ? Component.text(item.getAmount() + "x ", NamedTextColor.WHITE).append(name)
                : name;
    }
}
