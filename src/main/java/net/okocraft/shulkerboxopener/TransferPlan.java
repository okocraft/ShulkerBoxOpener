package net.okocraft.shulkerboxopener;

import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.InventoryAction;

/** The quantity changes for one cursor-to-slot transfer. Swaps are unsupported. */
record TransferPlan(int slotAmount, int cursorAmount, Direction direction) {

    enum Direction {
        WITHDRAW,
        DEPOSIT
    }

    static boolean isSupportedClick(ClickType click, InventoryAction action) {
        return switch (click) {
            case LEFT -> action == InventoryAction.PICKUP_ALL
                    || action == InventoryAction.PLACE_ALL
                    || action == InventoryAction.PLACE_SOME;
            case RIGHT -> action == InventoryAction.PICKUP_HALF
                    || action == InventoryAction.PLACE_ONE;
            default -> false;
        };
    }

    static TransferPlan create(int slotAmount, int cursorAmount, boolean similar,
            ClickType click, boolean mayDeposit, int stackLimit) {
        if ((click != ClickType.LEFT && click != ClickType.RIGHT)
                || slotAmount < 0 || cursorAmount < 0 || stackLimit < 1
                || (slotAmount == 0 && cursorAmount == 0)) {
            return null;
        }

        if (cursorAmount == 0) {
            int taken = click == ClickType.LEFT ? slotAmount : (slotAmount + 1) / 2;
            return new TransferPlan(slotAmount - taken, taken, Direction.WITHDRAW);
        }

        if (!mayDeposit || (slotAmount > 0 && !similar)) {
            return null;
        }

        int space = stackLimit - slotAmount;
        int deposited = Math.min(space, click == ClickType.RIGHT ? 1 : cursorAmount);
        if (deposited <= 0) {
            return null;
        }
        return new TransferPlan(slotAmount + deposited, cursorAmount - deposited, Direction.DEPOSIT);
    }
}
