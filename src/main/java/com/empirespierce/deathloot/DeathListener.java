package com.empirespierce.deathloot;

import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.inventory.CraftingInventory;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * PvP death:   victim keeps everything; their inventory (not armor) is held while
 *              the killer picks one item, then the rest goes back to them.
 * Other death: everything drops except armor and the offhand item.
 */
final class DeathListener implements Listener {

    private static final int OFFHAND_SLOT = 40;

    private final DeathLootPlugin plugin;
    private final CombatTracker tracker;
    private final OwedItemStore store;
    private final LootManager loot;

    DeathListener(DeathLootPlugin plugin, CombatTracker tracker, OwedItemStore store, LootManager loot) {
        this.plugin = plugin;
        this.tracker = tracker;
        this.store = store;
        this.loot = loot;
    }

    /** How long after joining a death counts as a combat-log plugin's "your NPC died" kill. */
    private static final long FOLLOW_UP_WINDOW_MILLIS = 15_000L;

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onDeath(PlayerDeathEvent event) {
        // Respect the keepInventory gamerule or another plugin that already decided to keep everything.
        if (event.getKeepInventory()) {
            return;
        }
        Player victim = event.getPlayer();

        // A combat-log NPC is a fake player: it is not the player the server has online under that ID.
        boolean npc = Bukkit.getPlayer(victim.getUniqueId()) != victim;
        UUID owner = victim.getUniqueId();
        String ownerName = victim.getName();
        if (npc) {
            OfflinePlayer real = resolveOwner(victim);
            if (real != null) {
                owner = real.getUniqueId();
                if (real.getName() != null) {
                    ownerName = real.getName();
                }
                plugin.getLogger().info("Combat-log NPC '" + victim.getName() + "' (" + victim.getUniqueId()
                        + ") died; its items belong to " + ownerName + " (" + owner + ").");
            } else {
                plugin.getLogger().warning("Combat-log NPC '" + victim.getName() + "' (" + victim.getUniqueId()
                        + ") died but its player could not be found. Items are held under the NPC's ID;"
                        + " use /loot owed and /loot recover to return them.");
            }
        } else if (store.hasStale(owner) && loot.joinedWithin(owner, FOLLOW_UP_WINDOW_MILLIS)) {
            // The combat-log plugin is killing the player on rejoin because their NPC died.
            // That death was already handled when the NPC died: drop nothing here.
            event.setKeepInventory(true);
            event.getDrops().clear();
            tracker.clear(owner);
            return;
        }

        UUID killerId = findKiller(victim, event);
        tracker.clear(victim.getUniqueId());
        if (killerId != null && killerId.equals(owner)) {
            killerId = null;
        }

        // From here on the server keeps the inventory as-is and only drops what is in getDrops().
        event.setKeepInventory(true);
        event.getDrops().clear();

        Map<Integer, ItemStack> loose = takeLooseItems(victim);
        boolean offhandTaken = false;
        if (killerId == null) {
            handleNonPvpDeath(victim, event.getDrops(), loose);
        } else {
            offhandTaken = handlePvpDeath(victim, owner, ownerName, killerId, loose);
        }

        if (npc && Bukkit.getPlayer(owner) == null) {
            // The real player's saved inventory still has the NPC's items in it. Wipe that copy
            // when they are next in the game, so nothing is duplicated.
            Set<Integer> stale = new HashSet<>();
            for (int slot = 0; slot <= 35; slot++) {
                stale.add(slot);
            }
            if (offhandTaken) {
                stale.add(OFFHAND_SLOT);
            }
            store.markStale(owner, stale);
        }
    }

    /**
     * Finds the real player behind a combat-log NPC: first by ID (some plugins give the NPC
     * the player's own ID), then by name (most plugins name the NPC after the player).
     */
    private static OfflinePlayer resolveOwner(Player npc) {
        OfflinePlayer byId = Bukkit.getOfflinePlayer(npc.getUniqueId());
        if (byId.hasPlayedBefore()) {
            return byId;
        }
        String name = npc.getName().replaceAll("\u00a7.", "");
        List<String> candidates = new ArrayList<>();
        candidates.add(name);
        candidates.addAll(Arrays.asList(name.split("[^A-Za-z0-9_]+")));
        for (String candidate : candidates) {
            if (candidate.length() < 3 || candidate.length() > 16) {
                continue;
            }
            OfflinePlayer cached = Bukkit.getOfflinePlayerIfCached(candidate);
            if (cached != null && cached.hasPlayedBefore() && !cached.getUniqueId().equals(npc.getUniqueId())) {
                return cached;
            }
        }
        return null;
    }

    // ---------------------------------------------------------------- killer

    /**
     * 1. Vanilla kill credit (last player hit within 5 seconds).
     * 2. Whatever the death's damage source points back to (arrows, wolves, TNT...).
     * 3. Our own tracker: any player who hurt them within combat-window-seconds.
     *    This is what catches "fell from a high place while trying to escape X",
     *    "walked into fire while fighting X", "tried to swim in lava to escape X",
     *    "didn't want to live in the same world as X", and so on.
     */
    private UUID findKiller(Player victim, PlayerDeathEvent event) {
        UUID self = victim.getUniqueId();
        Player credited = victim.getKiller();
        if (credited != null && !credited.getUniqueId().equals(self)) {
            return credited.getUniqueId();
        }
        UUID fromSource = CombatTracker.playerBehind(event.getDamageSource(), null);
        if (fromSource != null && !fromSource.equals(self)) {
            return fromSource;
        }
        return tracker.recentAttacker(self);
    }

    // ------------------------------------------------------------- non-PvP

    private void handleNonPvpDeath(Player victim, List<ItemStack> drops, Map<Integer, ItemStack> loose) {
        PlayerInventory inventory = victim.getInventory();
        for (int slot = 0; slot <= 35; slot++) {
            ItemStack item = inventory.getItem(slot);
            if (OwedItemStore.isEmpty(item)) {
                continue;
            }
            inventory.setItem(slot, null);
            addDrop(drops, item);
        }
        for (ItemStack item : loose.values()) {
            addDrop(drops, item);
        }
        // Armor (slots 36-39) and offhand (40) stay in the inventory and come back on respawn.
    }

    /** Same as vanilla: Curse of Vanishing items disappear instead of dropping. */
    private static void addDrop(List<ItemStack> drops, ItemStack item) {
        if (!item.containsEnchantment(Enchantment.VANISHING_CURSE)) {
            drops.add(item);
        }
    }

    // ----------------------------------------------------------------- PvP

    /** Returns true if the offhand item was put up for the pick. */
    private boolean handlePvpDeath(Player victim, UUID owner, String ownerName, UUID killerId, Map<Integer, ItemStack> loose) {
        PlayerInventory inventory = victim.getInventory();
        Map<Integer, ItemStack> pickable = new LinkedHashMap<>();
        for (int slot = 0; slot <= 35; slot++) {
            moveToMap(inventory, slot, pickable);
        }
        boolean offhandTaken = false;
        if (plugin.offhandPickable()) {
            offhandTaken = moveToMap(inventory, OFFHAND_SLOT, pickable);
        }
        pickable.putAll(loose);
        if (pickable.isEmpty()) {
            return offhandTaken;
        }

        String recordId = UUID.randomUUID().toString();
        Player killer = Bukkit.getPlayer(killerId);
        if (killer == null) {
            // Killer is offline (e.g. died to someone who already logged off): nobody to pick,
            // so the victim simply gets everything back when they respawn.
            store.put(owner, recordId, pickable, false);
            return offhandTaken;
        }
        // Hold the items while the killer chooses. Saved to disk right away.
        store.put(owner, recordId, pickable, true);
        LootSession session = new LootSession(recordId, killerId, owner, ownerName, plugin.pickTimeSeconds());
        loot.start(session, killer);
        return offhandTaken;
    }

    private static boolean moveToMap(Inventory inventory, int slot, Map<Integer, ItemStack> into) {
        ItemStack item = inventory.getItem(slot);
        if (OwedItemStore.isEmpty(item)) {
            return false;
        }
        into.put(slot, item);
        inventory.setItem(slot, null);
        return true;
    }

    // --------------------------------------------------------- loose items

    /**
     * Items not in a normal slot: the one held on the cursor, and anything sitting
     * in the 2x2 crafting grid or an open crafting table. Taken out so they can't
     * be used to dodge the rules.
     */
    private static Map<Integer, ItemStack> takeLooseItems(Player victim) {
        Map<Integer, ItemStack> loose = new LinkedHashMap<>();
        ItemStack cursor = victim.getItemOnCursor();
        if (!OwedItemStore.isEmpty(cursor)) {
            loose.put(OwedItemStore.CURSOR_SLOT, cursor.clone());
            victim.setItemOnCursor(null);
        }
        Inventory top = victim.getOpenInventory().getTopInventory();
        if (top instanceof CraftingInventory crafting) {
            ItemStack[] matrix = crafting.getMatrix();
            boolean any = false;
            for (int i = 0; i < matrix.length; i++) {
                if (!OwedItemStore.isEmpty(matrix[i])) {
                    loose.put(OwedItemStore.CRAFTING_SLOT_BASE + i, matrix[i].clone());
                    any = true;
                }
            }
            if (any) {
                crafting.setMatrix(new ItemStack[matrix.length]);
                crafting.setResult(null);
            }
        }
        return loose;
    }
}
