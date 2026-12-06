package net.okocraft.shulkerboxopener;

import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.InventoryAction;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TransferPlanTest {

    @Test
    void takingFromBoxDebitsItBeforeCursorCredit() {
        TransferPlan left = TransferPlan.create(5, 0, false, ClickType.LEFT, true, 64);
        assertEquals(0, left.slotAmount());
        assertEquals(5, left.cursorAmount());
        assertEquals(TransferPlan.Direction.WITHDRAW, left.direction());

        TransferPlan right = TransferPlan.create(5, 0, false, ClickType.RIGHT, true, 64);
        assertEquals(2, right.slotAmount());
        assertEquals(3, right.cursorAmount());
    }

    @Test
    void puttingIntoBoxDebitsCursorAndRespectsStackLimit() {
        TransferPlan left = TransferPlan.create(63, 5, true, ClickType.LEFT, true, 64);
        assertEquals(64, left.slotAmount());
        assertEquals(4, left.cursorAmount());
        assertEquals(TransferPlan.Direction.DEPOSIT, left.direction());

        TransferPlan right = TransferPlan.create(0, 5, false, ClickType.RIGHT, true, 64);
        assertEquals(1, right.slotAmount());
        assertEquals(4, right.cursorAmount());
    }

    @Test
    void rejectsSwapsAndForbiddenDeposits() {
        assertNull(TransferPlan.create(2, 3, false, ClickType.LEFT, true, 64));
        assertNull(TransferPlan.create(0, 3, false, ClickType.LEFT, false, 64));
        assertNull(TransferPlan.create(64, 1, true, ClickType.LEFT, true, 64));
        assertNull(TransferPlan.create(1, 0, false, ClickType.SHIFT_LEFT, true, 64));
    }

    @Test
    void everyPlannedTransferPreservesItemCount() {
        for (int slotAmount = 0; slotAmount <= 64; slotAmount++) {
            for (int cursorAmount = 0; cursorAmount <= 64; cursorAmount++) {
                for (ClickType click : new ClickType[]{ClickType.LEFT, ClickType.RIGHT}) {
                    TransferPlan plan = TransferPlan.create(slotAmount, cursorAmount, true, click, true, 64);
                    if (plan != null) {
                        assertEquals(slotAmount + cursorAmount, plan.slotAmount() + plan.cursorAmount());
                        assertTrue(plan.slotAmount() <= 64);
                        assertTrue(plan.cursorAmount() <= 64);
                    }
                }
            }
        }
    }

    @Test
    void onlyPlainLeftAndRightActionsAreHandled() {
        assertTrue(TransferPlan.isSupportedClick(ClickType.LEFT, InventoryAction.PICKUP_ALL));
        assertTrue(TransferPlan.isSupportedClick(ClickType.RIGHT, InventoryAction.PLACE_ONE));
        assertFalse(TransferPlan.isSupportedClick(ClickType.LEFT, InventoryAction.PICKUP_HALF));
        assertFalse(TransferPlan.isSupportedClick(ClickType.RIGHT, InventoryAction.PLACE_ALL));
        assertFalse(TransferPlan.isSupportedClick(ClickType.LEFT, InventoryAction.PICKUP_SOME));
        assertFalse(TransferPlan.isSupportedClick(ClickType.LEFT, InventoryAction.SWAP_WITH_CURSOR));
        assertFalse(TransferPlan.isSupportedClick(ClickType.SHIFT_LEFT, InventoryAction.MOVE_TO_OTHER_INVENTORY));
        assertFalse(TransferPlan.isSupportedClick(ClickType.NUMBER_KEY, InventoryAction.HOTBAR_SWAP));
        assertFalse(TransferPlan.isSupportedClick(ClickType.SWAP_OFFHAND, InventoryAction.HOTBAR_SWAP));
        assertFalse(TransferPlan.isSupportedClick(ClickType.DOUBLE_CLICK, InventoryAction.COLLECT_TO_CURSOR));
        assertFalse(TransferPlan.isSupportedClick(ClickType.DROP, InventoryAction.DROP_ALL_SLOT));
        assertFalse(TransferPlan.isSupportedClick(ClickType.CREATIVE, InventoryAction.CLONE_STACK));
        assertFalse(TransferPlan.isSupportedClick(ClickType.LEFT, InventoryAction.UNKNOWN));
    }
}
