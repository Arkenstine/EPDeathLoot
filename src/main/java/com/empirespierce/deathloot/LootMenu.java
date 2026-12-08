package com.empirespierce.deathloot;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;

import java.util.HashMap;
import java.util.Map;

/**
 * The chest menu the killer picks from. Layout (6 rows):
 *   rows 1-3  victim's main inventory (slots 9-35)
 *   row 4     victim's hotbar (slots 0-8)
 *   row 5     divider
 *   row 6     offhand (if pickable), item on cursor, 2x2 crafting grid
 */
final class LootMenu implements InventoryHolder {

    final LootSession session;
    private final Inventory inventory;
    /** menu slot -> original slot key in the owed-item record */
    private final Map<Integer, Integer> menuToOrigin = new HashMap<>();

    LootMenu(LootSession session, Map<Integer, ItemStack> items) {
        this.session = session;
        this.inventory = Bukkit.createInventory(this, 54,
                Component.text("Take 1 item from " + session.victimName, NamedTextColor.DARK_RED));

        int nextLooseSlot = 45;
        for (Map.Entry<Integer, ItemStack> entry : items.entrySet()) {
            int origin = entry.getKey();
            ItemStack item = entry.getValue();
            if (OwedItemStore.isEmpty(item)) {
                continue;
            }
            int menuSlot;
            if (origin >= 9 && origin <= 35) {
                menuSlot = origin - 9;
            } else if (origin >= 0 && origin <= 8) {
                menuSlot = 27 + origin;
            } else if (nextLooseSlot <= 53) {
                menuSlot = nextLooseSlot++;
            } else {
                continue;
            }
            menuToOrigin.put(menuSlot, origin);
            inventory.setItem(menuSlot, item.clone());
        }

        ItemStack divider = new ItemStack(Material.GRAY_STAINED_GLASS_PANE);
        ItemMeta meta = divider.getItemMeta();
        meta.displayName(Component.text("Click one item to take it", NamedTextColor.GRAY));
        divider.setItemMeta(meta);
        for (int slot = 36; slot <= 44; slot++) {
            inventory.setItem(slot, divider);
        }
    }

    /** Original slot key for a clicked menu slot, or null if that slot has no item. */
    Integer originFor(int menuSlot) {
        return menuToOrigin.get(menuSlot);
    }

    @Override
    public Inventory getInventory() {
        return inventory;
    }
}
