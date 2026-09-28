package net.okocraft.shulkerboxopener.servertest;

import org.bukkit.Material;
import org.bukkit.block.ShulkerBox;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Item;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.BlockStateMeta;
import org.bukkit.plugin.java.JavaPlugin;

/** A separate plugin included only in the isolated server test process. */
public final class ProbePlugin extends JavaPlugin implements Listener {

    @Override
    public void onEnable() {
        getServer().getPluginManager().registerEvents(this, this);
        getCommand("sbotest").setExecutor(this::onCommand);
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        event.getPlayer().addAttachment(this, "shulkerboxopener.use", true);
    }

    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!(sender instanceof Player player) || args.length == 0) {
            sender.sendMessage("Usage: /sbotest reset [base|hotbar|collect] or /sbotest snapshot");
            return true;
        }
        if (args[0].equalsIgnoreCase("reset")) {
            String scenario = args.length > 1 ? args[1].toLowerCase(java.util.Locale.ROOT) : "base";
            if (!scenario.equals("base") && !scenario.equals("hotbar") && !scenario.equals("collect")) {
                sender.sendMessage("SBO_ERROR unknown scenario");
                return true;
            }
            reset(player, scenario);
            player.sendMessage("SBO_RESET " + scenario);
            return true;
        }
        if (args[0].equalsIgnoreCase("snapshot")) {
            player.sendMessage(snapshot(player));
            return true;
        }
        if (args[0].equalsIgnoreCase("corrupt")) {
            // Simulate another plugin replacing the authoritative box during a session.
            ItemStack source = player.getInventory().getItem(9);
            if (source == null || !(source.getItemMeta() instanceof BlockStateMeta sourceMeta)
                    || !(sourceMeta.getBlockState() instanceof ShulkerBox sourceBox)) {
                player.sendMessage("SBO_ERROR no source box");
                return true;
            }
            ItemStack altered = source.clone();
            BlockStateMeta alteredMeta = (BlockStateMeta) altered.getItemMeta();
            ShulkerBox alteredBox = (ShulkerBox) alteredMeta.getBlockState();
            alteredBox.getSnapshotInventory().setItem(0, new ItemStack(Material.STONE, 4));
            alteredMeta.setBlockState(alteredBox);
            altered.setItemMeta(alteredMeta);
            player.getInventory().setItem(9, altered);
            player.updateInventory();
            player.sendMessage("SBO_CORRUPT source-box");
            return true;
        }
        sender.sendMessage("SBO_ERROR unknown command");
        return true;
    }

    private void reset(Player player, String scenario) {
        player.closeInventory();
        player.setItemOnCursor(null);
        player.getInventory().clear();
        for (org.bukkit.entity.Entity entity : player.getNearbyEntities(12, 12, 12)) {
            if (entity instanceof Item item && (item.getItemStack().getType() == Material.STONE
                    || item.getItemStack().getType() == Material.DIAMOND)) {
                item.remove();
            }
        }

        ItemStack boxItem = new ItemStack(Material.SHULKER_BOX);
        BlockStateMeta meta = (BlockStateMeta) boxItem.getItemMeta();
        ShulkerBox box = (ShulkerBox) meta.getBlockState();
        box.getSnapshotInventory().setItem(0,
                new ItemStack(Material.STONE, scenario.equals("collect") ? 2 : 5));
        if (scenario.equals("collect")) {
            box.getSnapshotInventory().setItem(1, new ItemStack(Material.STONE, 3));
            player.getInventory().setItem(10, new ItemStack(Material.STONE, 1));
        } else {
            player.getInventory().setItem(10, new ItemStack(Material.DIAMOND, 3));
            if (scenario.equals("hotbar")) {
                player.getInventory().setItem(0, new ItemStack(Material.DIAMOND, 2));
            }
        }
        meta.setBlockState(box);
        boxItem.setItemMeta(meta);
        player.getInventory().setItem(9, boxItem);
        player.updateInventory();
    }

    private String snapshot(Player player) {
        int boxes = 0;
        int sourceSlot = -1;
        int boxStone = 0;
        int boxDiamond = 0;
        int boxSlot0Stone = 0;
        int boxSlot1Stone = 0;
        int boxSlot0Diamond = 0;
        int playerStone = 0;
        int playerDiamond = 0;
        for (int slot = 0; slot < player.getInventory().getSize(); slot++) {
            ItemStack item = player.getInventory().getItem(slot);
            if (item == null) {
                continue;
            }
            if (item.getItemMeta() instanceof BlockStateMeta meta
                    && meta.getBlockState() instanceof ShulkerBox box) {
                boxes++;
                if (sourceSlot < 0) {
                    sourceSlot = slot;
                    boxSlot0Stone = count(box.getSnapshotInventory().getItem(0), Material.STONE);
                    boxSlot1Stone = count(box.getSnapshotInventory().getItem(1), Material.STONE);
                    boxSlot0Diamond = count(box.getSnapshotInventory().getItem(0), Material.DIAMOND);
                }
                for (ItemStack content : box.getSnapshotInventory().getContents()) {
                    boxStone += count(content, Material.STONE);
                    boxDiamond += count(content, Material.DIAMOND);
                }
            } else {
                playerStone += count(item, Material.STONE);
                playerDiamond += count(item, Material.DIAMOND);
            }
        }
        ItemStack cursor = player.getItemOnCursor();
        int cursorStone = count(cursor, Material.STONE);
        int cursorDiamond = count(cursor, Material.DIAMOND);
        int droppedStone = 0;
        int droppedDiamond = 0;
        for (org.bukkit.entity.Entity entity : player.getNearbyEntities(12, 12, 12)) {
            if (entity instanceof Item item) {
                droppedStone += count(item.getItemStack(), Material.STONE);
                droppedDiamond += count(item.getItemStack(), Material.DIAMOND);
            }
        }
        return "SBO_SNAPSHOT"
                + " boxes=" + boxes
                + " sourceSlot=" + sourceSlot
                + " boxStone=" + boxStone
                + " playerStone=" + playerStone
                + " cursorStone=" + cursorStone
                + " droppedStone=" + droppedStone
                + " totalStone=" + (boxStone + playerStone + cursorStone + droppedStone)
                + " boxDiamond=" + boxDiamond
                + " playerDiamond=" + playerDiamond
                + " cursorDiamond=" + cursorDiamond
                + " droppedDiamond=" + droppedDiamond
                + " totalDiamond=" + (boxDiamond + playerDiamond + cursorDiamond + droppedDiamond)
                + " boxSlot0Stone=" + boxSlot0Stone
                + " boxSlot1Stone=" + boxSlot1Stone
                + " boxSlot0Diamond=" + boxSlot0Diamond;
    }

    private static int count(ItemStack item, Material type) {
        return item != null && item.getType() == type ? item.getAmount() : 0;
    }
}
