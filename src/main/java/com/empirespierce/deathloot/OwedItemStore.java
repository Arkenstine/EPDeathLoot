package com.empirespierce.deathloot;

import org.bukkit.Location;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;

import java.io.File;
import java.io.IOException;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Level;

/**
 * Items that belong to a player but are not in their inventory right now:
 * a PvP victim's inventory while the killer is choosing, or items waiting
 * for a player who is dead or offline.
 *
 * This is the single source of truth for those items and is saved to disk on
 * every change, so a crash or restart never deletes anyone's stuff. After a
 * restart every record is simply handed back to its owner.
 */
final class OwedItemStore {

    /** Slot keys 0-40 are real inventory slots. Higher keys are "loose" items. */
    static final int CURSOR_SLOT = 100;
    static final int CRAFTING_SLOT_BASE = 101;

    private final DeathLootPlugin plugin;
    private final File file;

    /** victim -> recordId -> (original slot -> item) */
    private final Map<UUID, Map<String, Map<Integer, ItemStack>>> records = new HashMap<>();
    /** Records a killer is still choosing from. In memory only: a restart unlocks everything. */
    private final Set<String> locked = new HashSet<>();
    /**
     * Combat-log NPC deaths: the real player's saved inventory still holds a stale copy of
     * what the NPC was carrying. These slots get wiped once, when the player is next back
     * in the game, before their owed items are handed over. Prevents dupes.
     */
    private final Map<UUID, Set<Integer>> staleSlots = new HashMap<>();

    OwedItemStore(DeathLootPlugin plugin) {
        this.plugin = plugin;
        this.file = new File(plugin.getDataFolder(), "owed-items.yml");
    }

    // ------------------------------------------------------------------ records

    void put(UUID owner, String recordId, Map<Integer, ItemStack> items, boolean lock) {
        records.computeIfAbsent(owner, k -> new LinkedHashMap<>()).put(recordId, new LinkedHashMap<>(items));
        if (lock) {
            locked.add(recordId);
        }
        save();
    }

    Map<Integer, ItemStack> get(UUID owner, String recordId) {
        Map<String, Map<Integer, ItemStack>> byRecord = records.get(owner);
        return byRecord == null ? null : byRecord.get(recordId);
    }

    /** Removes one item from a record (the killer's pick). Returns null if it is no longer there. */
    ItemStack take(UUID owner, String recordId, int slot) {
        Map<Integer, ItemStack> record = get(owner, recordId);
        if (record == null) {
            return null;
        }
        ItemStack item = record.remove(slot);
        save();
        return item;
    }

    void unlock(String recordId) {
        locked.remove(recordId);
    }

    // -------------------------------------------------------------- NPC support

    void markStale(UUID owner, Set<Integer> slots) {
        staleSlots.computeIfAbsent(owner, k -> new HashSet<>()).addAll(slots);
        save();
    }

    boolean hasStale(UUID owner) {
        return staleSlots.containsKey(owner);
    }

    /** Moves every record owned by one ID to another (admin recovery). Returns the number of items moved. */
    int reassign(UUID from, UUID to) {
        Map<String, Map<Integer, ItemStack>> byRecord = records.remove(from);
        if (byRecord == null) {
            return 0;
        }
        int count = 0;
        Map<String, Map<Integer, ItemStack>> target = records.computeIfAbsent(to, k -> new LinkedHashMap<>());
        for (Map.Entry<String, Map<Integer, ItemStack>> entry : byRecord.entrySet()) {
            // Recovered items are simply added to the inventory, never into specific slots.
            Map<Integer, ItemStack> moved = new LinkedHashMap<>();
            int i = 0;
            for (ItemStack item : entry.getValue().values()) {
                moved.put(1000 + i++, item);
                count++;
            }
            target.put(entry.getKey(), moved);
        }
        save();
        return count;
    }

    /** owner -> number of items held for them (for /loot owed). */
    Map<UUID, Integer> summary() {
        Map<UUID, Integer> out = new LinkedHashMap<>();
        for (Map.Entry<UUID, Map<String, Map<Integer, ItemStack>>> entry : records.entrySet()) {
            int count = 0;
            for (Map<Integer, ItemStack> record : entry.getValue().values()) {
                count += record.size();
            }
            out.put(entry.getKey(), count);
        }
        return out;
    }

    // ----------------------------------------------------------------- delivery

    /**
     * Gives a player every unlocked record they are owed. Items go back to their
     * original slot when it is free, otherwise anywhere in the inventory, and
     * anything that does not fit is dropped at their feet.
     */
    void deliver(Player player) {
        if (!player.isOnline() || player.isDead()) {
            return;
        }
        boolean changed = false;
        PlayerInventory inventory = player.getInventory();

        // First wipe the stale copy left behind by a combat-log NPC death.
        Set<Integer> stale = staleSlots.remove(player.getUniqueId());
        if (stale != null) {
            for (int slot : stale) {
                inventory.setItem(slot, null);
            }
            changed = true;
        }

        Map<String, Map<Integer, ItemStack>> byRecord = records.get(player.getUniqueId());
        if (byRecord == null) {
            if (changed) {
                save();
            }
            return;
        }
        Iterator<Map.Entry<String, Map<Integer, ItemStack>>> it = byRecord.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, Map<Integer, ItemStack>> entry = it.next();
            if (locked.contains(entry.getKey())) {
                continue;
            }
            for (Map.Entry<Integer, ItemStack> slotItem : entry.getValue().entrySet()) {
                int slot = slotItem.getKey();
                ItemStack item = slotItem.getValue();
                if (isEmpty(item)) {
                    continue;
                }
                if (slot >= 0 && slot <= 40 && isEmpty(inventory.getItem(slot))) {
                    inventory.setItem(slot, item);
                } else {
                    dropAll(player.getLocation(), inventory.addItem(item));
                }
            }
            it.remove();
            changed = true;
        }
        if (byRecord.isEmpty()) {
            records.remove(player.getUniqueId());
        }
        if (changed) {
            save();
        }
    }

    static void dropAll(Location location, Map<Integer, ItemStack> leftovers) {
        for (ItemStack left : leftovers.values()) {
            location.getWorld().dropItemNaturally(location, left);
        }
    }

    static boolean isEmpty(ItemStack item) {
        return item == null || item.isEmpty();
    }

    // -------------------------------------------------------------- persistence

    void load() {
        records.clear();
        locked.clear();
        staleSlots.clear();
        if (!file.exists()) {
            return;
        }
        YamlConfiguration yaml = YamlConfiguration.loadConfiguration(file);
        ConfigurationSection staleSection = yaml.getConfigurationSection("stale");
        if (staleSection != null) {
            for (String uuidKey : staleSection.getKeys(false)) {
                try {
                    staleSlots.put(UUID.fromString(uuidKey), new HashSet<>(staleSection.getIntegerList(uuidKey)));
                } catch (IllegalArgumentException ignored) {
                    // bad key, skip
                }
            }
        }
        ConfigurationSection victims = yaml.getConfigurationSection("owed");
        if (victims == null) {
            return;
        }
        int count = 0;
        for (String uuidKey : victims.getKeys(false)) {
            UUID owner;
            try {
                owner = UUID.fromString(uuidKey);
            } catch (IllegalArgumentException e) {
                continue;
            }
            ConfigurationSection recordSection = victims.getConfigurationSection(uuidKey);
            if (recordSection == null) {
                continue;
            }
            for (String recordId : recordSection.getKeys(false)) {
                ConfigurationSection slots = recordSection.getConfigurationSection(recordId);
                if (slots == null) {
                    continue;
                }
                Map<Integer, ItemStack> items = new LinkedHashMap<>();
                for (String slotKey : slots.getKeys(false)) {
                    try {
                        byte[] bytes = Base64.getDecoder().decode(slots.getString(slotKey, ""));
                        items.put(Integer.parseInt(slotKey), ItemStack.deserializeBytes(bytes));
                        count++;
                    } catch (RuntimeException e) {
                        plugin.getLogger().log(Level.SEVERE, "Could not load owed item " + uuidKey + "/" + recordId + "/" + slotKey
                                + " (left in owed-items.yml, fix by hand)", e);
                    }
                }
                if (!items.isEmpty()) {
                    records.computeIfAbsent(owner, k -> new LinkedHashMap<>()).put(recordId, items);
                }
            }
        }
        if (count > 0) {
            plugin.getLogger().info("Loaded " + count + " owed item(s); they will be returned when their owners are online and alive.");
        }
    }

    void save() {
        YamlConfiguration yaml = new YamlConfiguration();
        for (Map.Entry<UUID, Set<Integer>> stale : staleSlots.entrySet()) {
            yaml.set("stale." + stale.getKey(), new java.util.ArrayList<>(stale.getValue()));
        }
        for (Map.Entry<UUID, Map<String, Map<Integer, ItemStack>>> victim : records.entrySet()) {
            for (Map.Entry<String, Map<Integer, ItemStack>> record : victim.getValue().entrySet()) {
                for (Map.Entry<Integer, ItemStack> slotItem : record.getValue().entrySet()) {
                    if (isEmpty(slotItem.getValue())) {
                        continue;
                    }
                    String path = "owed." + victim.getKey() + "." + record.getKey() + "." + slotItem.getKey();
                    yaml.set(path, Base64.getEncoder().encodeToString(slotItem.getValue().serializeAsBytes()));
                }
            }
        }
        try {
            plugin.getDataFolder().mkdirs();
            File tmp = new File(file.getParentFile(), file.getName() + ".tmp");
            yaml.save(tmp);
            java.nio.file.Files.move(tmp.toPath(), file.toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            plugin.getLogger().log(Level.SEVERE, "Could not save owed-items.yml", e);
        }
    }
}
