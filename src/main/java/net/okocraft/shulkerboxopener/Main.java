package net.okocraft.shulkerboxopener;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.block.BlockState;
import org.bukkit.block.Chest;
import org.bukkit.block.Container;
import org.bukkit.block.DoubleChest;
import org.bukkit.block.ShulkerBox;
import org.bukkit.craftbukkit.inventory.CraftItemStack;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.InventoryAction;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.inventory.InventoryType;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryView;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.BlockStateMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

public class Main extends JavaPlugin implements Listener {

    private final Map<UUID, Session> sessions = new ConcurrentHashMap<>();
    private final Map<Inventory, Session> activeDisplays = new ConcurrentHashMap<>();
    private final Set<InventoryClickEvent> protectedClicks = ConcurrentHashMap.newKeySet();
    private final Set<InventoryClickEvent> nativeDropClicks = ConcurrentHashMap.newKeySet();
    private final Set<InventoryDragEvent> protectedDrags = ConcurrentHashMap.newKeySet();
    private final Set<UUID> pendingDrags = ConcurrentHashMap.newKeySet();
    private NamespacedKey sessionKey;
    private AuditLog auditLog;

    private record Session(Inventory display, Inventory source, int sourceSlot, InventoryView previousView, String id,
            AtomicReference<ItemStack> expectedSource, AtomicBoolean restorePrevious,
            AtomicReference<AuditLog.Trace> trace, AtomicBoolean closing,
            Deque<AuditLog.TraceSummary> recentOperations) {
    }

    private record InventoryState(ItemStack[] top, ItemStack[] bottom, ItemStack cursor) {
        InventoryState copy() {
            return new InventoryState(copyStacks(top), copyStacks(bottom), copyItem(cursor));
        }
    }

    @Override
    public void onEnable() {
        sessionKey = new NamespacedKey(this, "open_session");
        auditLog = new AuditLog(this);
        getServer().getPluginManager().registerEvents(this, this);
    }

    @Override
    public void onDisable() {
        // A disabled plugin must never leave an editable copy of the box on screen.
        for (Session session : sessions.values()) {
            session.display().clear();
        }
        // The item is authoritative after every operation. A stale marker is harmless on restart.
        sessions.clear();
        activeDisplays.clear();
        protectedClicks.clear();
        nativeDropClicks.clear();
        protectedDrags.clear();
        pendingDrags.clear();
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    private void onInventoryClick(InventoryClickEvent event) {
        if (!(event.getWhoClicked() instanceof Player player)) {
            return;
        }

        Session session = sessions.get(player.getUniqueId());
        if (session != null) {
            if (pendingDrags.contains(player.getUniqueId()) || session.closing().get()) {
                protectedClicks.add(event);
                event.setCancelled(true);
                return;
            }
            AuditLog.Trace trace = new AuditLog.Trace("InventoryClickEvent",
                    event.getAction().name(), event.getClick().name(), event.getRawSlot(),
                    event.getSlot(), event.getHotbarButton(), event.isCancelled());
            trace.before = captureAuditSnapshot(session, event.getView(), true);
            session.trace().set(trace);
            try {
                if (session.display() != event.getView().getTopInventory()) {
                    failAndClose(player, session, "display-view-changed");
                    sessions.remove(player.getUniqueId(), session);
                    activeDisplays.remove(session.display(), session);
                    retireSession(player, session, true);
                    return;
                }
                if (isNativeDrop(event, session) && !event.isCancelled()
                        && player.hasPermission("shulkerboxopener.use")
                        && isSourceValid(session)
                        && !hasSessionMarker(event.getView().getCursor(), session.id())) {
                    nativeDropClicks.add(event);
                    return;
                }
                protectedClicks.add(event);
                handleSessionClick(event, player, session);
            } catch (RuntimeException exception) {
                trace.exception = exception;
                failAndClose(player, session, "click-handler-exception");
                throw exception;
            } finally {
                if (!session.closing().get()) {
                    rememberOperation(session, trace);
                }
                session.trace().compareAndSet(trace, null);
            }
        } else if (activeDisplays.containsKey(event.getView().getTopInventory())) {
            protectedClicks.add(event);
            event.setCancelled(true);
        } else if (!event.isCancelled()) {
            handleOpenClick(event, player);
        }
    }

    private void handleOpenClick(InventoryClickEvent event, Player player) {
        InventoryView view = event.getView();
        if (!player.hasPermission("shulkerboxopener.use")
                || event.getRawSlot() < view.getTopInventory().getSize()
                || event.getAction() != InventoryAction.PICKUP_HALF
                || !isEmpty(view.getCursor())) {
            return;
        }

        ItemStack clicked = event.getCurrentItem();
        if (clicked == null || clicked.getAmount() != 1
                || !(clicked.getItemMeta() instanceof BlockStateMeta meta)
                || !(meta.getBlockState() instanceof ShulkerBox)) {
            return;
        }

        event.setCancelled(true);
        Inventory source = view.getBottomInventory();
        int sourceSlot = event.getSlot();
        ItemStack expected = clicked.clone();
        player.getScheduler().run(this, task -> openShulker(player, view, source, sourceSlot, expected), null);
    }

    private void openShulker(Player player, InventoryView originalView, Inventory source,
            int sourceSlot, ItemStack expected) {
        if (!player.isOnline()
                || !player.hasPermission("shulkerboxopener.use")
                || sessions.containsKey(player.getUniqueId())
                || player.getOpenInventory().getTopInventory() != originalView.getTopInventory()
                || !isEmpty(player.getOpenInventory().getCursor())) {
            return;
        }

        ItemStack item = source.getItem(sourceSlot);
        if (item == null || item.getAmount() != 1 || !item.isSimilar(expected)
                || !(item.getItemMeta() instanceof BlockStateMeta meta)
                || !(meta.getBlockState() instanceof ShulkerBox state)) {
            return;
        }

        Inventory display = Bukkit.createInventory(null, InventoryType.SHULKER_BOX);
        display.setContents(copyContents(state.getSnapshotInventory()));

        String id = UUID.randomUUID().toString();
        ItemStack marked = item.clone();
        BlockStateMeta markedMeta = (BlockStateMeta) marked.getItemMeta();
        markedMeta.getPersistentDataContainer().set(sessionKey, PersistentDataType.STRING, id);
        marked.setItemMeta(markedMeta);
        source.setItem(sourceSlot, marked);

        ItemStack markedInSlot = source.getItem(sourceSlot);
        if (!hasSessionMarker(markedInSlot, id)) {
            return;
        }
        Session session = new Session(display, source, sourceSlot, originalView, id,
                new AtomicReference<>(markedInSlot.clone()), new AtomicBoolean(true),
                new AtomicReference<>(), new AtomicBoolean(), new ArrayDeque<>());
        if (!isSourceValid(session)) {
            retireSession(player, session, true);
            return;
        }
        try {
            player.openInventory(display);
            if (player.getOpenInventory().getTopInventory() == display) {
                sessions.put(player.getUniqueId(), session);
                activeDisplays.put(display, session);
            } else {
                retireSession(player, session, true);
            }
        } catch (RuntimeException exception) {
            retireSession(player, session, true);
            throw exception;
        }
    }

    private static ItemStack[] copyContents(Inventory inventory) {
        return copyStacks(inventory.getContents());
    }

    private static ItemStack[] copyStacks(ItemStack[] contents) {
        contents = contents.clone();
        for (int slot = 0; slot < contents.length; slot++) {
            contents[slot] = copyItem(contents[slot]);
        }
        return contents;
    }

    private static ItemStack copyItem(ItemStack item) {
        return item == null ? null : item.clone();
    }

    private void handleSessionClick(InventoryClickEvent event, Player player, Session session) {
        boolean alreadyCancelled = event.isCancelled();
        event.setCancelled(true);

        int rawSlot = event.getRawSlot();
        if (pendingDrags.contains(player.getUniqueId())) {
            return;
        }
        if (alreadyCancelled || !player.hasPermission("shulkerboxopener.use")
                || !isSourceValid(session) || hasSessionMarker(event.getView().getCursor(), session.id())) {
            failAndClose(player, session, "click-precondition-failed");
            return;
        }
        if ((event.getClick() == ClickType.SHIFT_LEFT || event.getClick() == ClickType.SHIFT_RIGHT)
                && event.getAction() == InventoryAction.MOVE_TO_OTHER_INVENTORY) {
            transferShift(event.getView(), player, session, rawSlot, event.getSlot());
            return;
        }
        if ((event.getClick() == ClickType.LEFT || event.getClick() == ClickType.RIGHT)
                && event.getAction() == InventoryAction.SWAP_WITH_CURSOR) {
            swapWithCursor(event, player, session);
            return;
        }
        if ((event.getClick() == ClickType.NUMBER_KEY || event.getClick() == ClickType.SWAP_OFFHAND)
                && event.getAction() == InventoryAction.HOTBAR_SWAP) {
            transferHotbar(event, player, session);
            return;
        }
        if (event.getClick() == ClickType.DOUBLE_CLICK
                && event.getAction() == InventoryAction.COLLECT_TO_CURSOR) {
            collectToCursor(event.getView(), player, session);
            return;
        }
        if (rawSlot == InventoryView.OUTSIDE || rawSlot < 0
                || !isSupportedClick(event.getClick(), event.getAction())) {
            return;
        }

        int topSize = session.display().getSize();
        if (rawSlot < topSize) {
            transferTop(event.getView(), player, session, rawSlot, event.getClick());
        } else {
            int slot = event.getSlot();
            if (slot != session.sourceSlot()) {
                transferBottom(event.getView(), player, session, slot, event.getClick());
            }
        }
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

    private static boolean isNativeDrop(InventoryClickEvent event, Session session) {
        InventoryAction action = event.getAction();
        if (event.getRawSlot() == InventoryView.OUTSIDE) {
            return action == InventoryAction.DROP_ONE_CURSOR
                    || action == InventoryAction.DROP_ALL_CURSOR;
        }
        return event.getRawSlot() >= session.display().getSize()
                && event.getSlot() >= 0 && event.getSlot() < session.source().getSize()
                && event.getSlot() != session.sourceSlot()
                && (action == InventoryAction.DROP_ONE_SLOT
                        || action == InventoryAction.DROP_ALL_SLOT);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    private void onInventoryDrag(InventoryDragEvent event) {
        Session active = activeDisplays.get(event.getView().getTopInventory());
        if (active != null) {
            protectedDrags.add(event);
            boolean alreadyCancelled = event.isCancelled();
            event.setCancelled(true);
            if (event.getWhoClicked() instanceof Player player
                    && sessions.get(player.getUniqueId()) == active) {
                if (pendingDrags.contains(player.getUniqueId()) || active.closing().get()) {
                    return;
                }
                AuditLog.Trace trace = new AuditLog.Trace("InventoryDragEvent",
                        "DRAG", event.getType().name(), -1, -1, -1, alreadyCancelled);
                trace.before = captureAuditSnapshot(active, event.getView(), true);
                active.trace().set(trace);
                if (alreadyCancelled || !player.hasPermission("shulkerboxopener.use")
                        || !isSourceValid(active)
                        || hasSessionMarker(event.getOldCursor(), active.id())) {
                    failAndClose(player, active, "drag-precondition-failed");
                    active.trace().compareAndSet(trace, null);
                } else {
                    Map<Integer, ItemStack> proposed = new HashMap<>();
                    event.getNewItems().forEach((slot, item) -> proposed.put(slot, copyItem(item)));
                    ItemStack oldCursor = copyItem(event.getOldCursor());
                    ItemStack resultCursor = copyItem(event.getCursor());
                    pendingDrags.add(player.getUniqueId());
                    player.getScheduler().run(this, task -> {
                        try {
                            pendingDrags.remove(player.getUniqueId());
                            if (sessions.get(player.getUniqueId()) == active
                                    && player.getOpenInventory().getTopInventory() == active.display()) {
                                transferDrag(player.getOpenInventory(), player, active,
                                        proposed, oldCursor, resultCursor);
                            }
                        } catch (RuntimeException exception) {
                            trace.exception = exception;
                            failAndClose(player, active, "drag-handler-exception");
                            throw exception;
                        } finally {
                            if (!active.closing().get()) {
                                rememberOperation(active, trace);
                            }
                            active.trace().compareAndSet(trace, null);
                        }
                    }, () -> {
                        pendingDrags.remove(player.getUniqueId());
                        active.trace().compareAndSet(trace, null);
                    });
                }
            }
        }
    }

    // A later listener must not turn our manual transaction into a second vanilla transaction.
    @EventHandler(priority = EventPriority.MONITOR)
    private void enforceClickCancellation(InventoryClickEvent event) {
        if (nativeDropClicks.remove(event)) {
            return;
        }
        if (protectedClicks.remove(event)
                || activeDisplays.containsKey(event.getView().getTopInventory())) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    private void enforceDragCancellation(InventoryDragEvent event) {
        if (protectedDrags.remove(event)
                || activeDisplays.containsKey(event.getView().getTopInventory())) {
            event.setCancelled(true);
        }
    }

    private void transferTop(InventoryView view, Player player, Session session, int slot, ClickType click) {
        ItemStack originalBox = session.source().getItem(session.sourceSlot());
        BlockStateMeta meta = (BlockStateMeta) originalBox.getItemMeta();
        ShulkerBox state = (ShulkerBox) meta.getBlockState();
        Inventory contents = state.getSnapshotInventory();
        ItemStack before = contents.getItem(slot);
        if (!sameItem(before, session.display().getItem(slot))) {
            failAndClose(player, session, "box-display-desync");
            session.display().setItem(slot, before);
            player.updateInventory();
            return;
        }

        ItemStack cursor = view.getCursor();
        boolean mayDeposit = isEmpty(cursor)
                || CraftItemStack.asNMSCopy(cursor).getItem().canFitInsideContainerItems();
        ItemStack slotTemplate = isEmpty(before) ? cursor : before;
        if (isEmpty(slotTemplate)) {
            return;
        }
        int stackLimit = Math.min(slotTemplate.getMaxStackSize(),
                Math.min(contents.getMaxStackSize(), session.display().getMaxStackSize()));
        TransferPlan plan = TransferPlan.create(amount(before), amount(cursor),
                !isEmpty(before) && !isEmpty(cursor) && before.isSimilar(cursor),
                click, mayDeposit, stackLimit);
        if (plan == null) {
            return;
        }
        auditStage(session, "top-plan:" + plan.direction() + ":slot=" + slot
                + ":before=" + amount(before) + ":cursor=" + amount(cursor)
                + ":after=" + plan.slotAmount() + ":cursorAfter=" + plan.cursorAmount());
        ItemStack updatedSlot = withAmount(slotTemplate, plan.slotAmount());
        ItemStack updatedCursor = withAmount(
                plan.direction() == TransferPlan.Direction.WITHDRAW ? before : cursor, plan.cursorAmount());

        ItemStack updatedBox = originalBox.clone();
        BlockStateMeta updatedMeta = (BlockStateMeta) updatedBox.getItemMeta();
        ShulkerBox updatedState = (ShulkerBox) updatedMeta.getBlockState();
        updatedState.getSnapshotInventory().setItem(slot, updatedSlot);
        updatedMeta.setBlockState(updatedState);
        updatedBox.setItemMeta(updatedMeta);
        AuditLog.Trace topTrace = session.trace().get();
        if (topTrace != null && topTrace.before != null && topTrace.before.top != null) {
            ItemStack[] intendedTop = copyStacks(topTrace.before.top);
            ItemStack[] intendedBottom = copyStacks(topTrace.before.bottom);
            intendedTop[slot] = copyItem(updatedSlot);
            intendedBottom[session.sourceSlot()] = updatedBox.clone();
            topTrace.intended = new AuditLog.Snapshot(intendedTop, intendedBottom, updatedCursor);
        }

        // Debit first, then credit. A failure can lose an item but cannot grant a second copy.
        if (plan.direction() == TransferPlan.Direction.DEPOSIT) {
            auditStage(session, "top-debit-cursor");
            view.setCursor(updatedCursor);
            if (!sameItem(view.getCursor(), updatedCursor) || !isSourceValid(session)) {
                failAndClose(player, session, "top-debit-cursor-or-source-failed");
                return;
            }
            auditStage(session, "top-credit-box");
            session.source().setItem(session.sourceSlot(), updatedBox);
            if (!sameItem(session.source().getItem(session.sourceSlot()), updatedBox)) {
                failAndClose(player, session, "top-credit-box-failed");
                return;
            }
            session.expectedSource().set(updatedBox.clone());
        } else {
            if (!isSourceValid(session)) {
                failAndClose(player, session, "top-withdraw-source-invalid");
                return;
            }
            auditStage(session, "top-debit-box");
            session.source().setItem(session.sourceSlot(), updatedBox);
            if (!sameItem(session.source().getItem(session.sourceSlot()), updatedBox)) {
                failAndClose(player, session, "top-debit-box-failed");
                return;
            }
            session.expectedSource().set(updatedBox.clone());
            auditStage(session, "top-credit-cursor");
            view.setCursor(updatedCursor);
            if (!sameItem(view.getCursor(), updatedCursor)) {
                failAndClose(player, session, "top-credit-cursor-failed");
                return;
            }
        }
        session.display().setItem(slot, updatedSlot);
        player.updateInventory();
        verifyConservation(player, session, view);
    }

    private void transferBottom(InventoryView view, Player player, Session session, int slot, ClickType click) {
        if (slot < 0 || slot >= session.source().getSize()) {
            return;
        }
        ItemStack before = session.source().getItem(slot);
        ItemStack cursor = view.getCursor();
        ItemStack slotTemplate = isEmpty(before) ? cursor : before;
        if (isEmpty(slotTemplate)) {
            return;
        }
        TransferPlan plan = TransferPlan.create(amount(before), amount(cursor),
                !isEmpty(before) && !isEmpty(cursor) && before.isSimilar(cursor),
                click, true, Math.min(slotTemplate.getMaxStackSize(), session.source().getMaxStackSize()));
        if (plan == null) {
            return;
        }
        auditStage(session, "bottom-plan:" + plan.direction() + ":slot=" + slot
                + ":before=" + amount(before) + ":cursor=" + amount(cursor)
                + ":after=" + plan.slotAmount() + ":cursorAfter=" + plan.cursorAmount());
        ItemStack updatedSlot = withAmount(slotTemplate, plan.slotAmount());
        ItemStack updatedCursor = withAmount(
                plan.direction() == TransferPlan.Direction.WITHDRAW ? before : cursor, plan.cursorAmount());
        AuditLog.Trace bottomTrace = session.trace().get();
        if (bottomTrace != null && bottomTrace.before != null && bottomTrace.before.top != null) {
            ItemStack[] intendedBottom = copyStacks(bottomTrace.before.bottom);
            intendedBottom[slot] = copyItem(updatedSlot);
            bottomTrace.intended = new AuditLog.Snapshot(bottomTrace.before.top, intendedBottom, updatedCursor);
        }

        if (plan.direction() == TransferPlan.Direction.DEPOSIT) {
            auditStage(session, "bottom-debit-cursor");
            view.setCursor(updatedCursor);
            if (!sameItem(view.getCursor(), updatedCursor)) {
                failAndClose(player, session, "bottom-debit-cursor-failed");
                return;
            }
            auditStage(session, "bottom-credit-slot");
            session.source().setItem(slot, updatedSlot);
            if (!sameItem(session.source().getItem(slot), updatedSlot)) {
                failAndClose(player, session, "bottom-credit-slot-failed");
                return;
            }
        } else {
            auditStage(session, "bottom-debit-slot");
            session.source().setItem(slot, updatedSlot);
            if (!sameItem(session.source().getItem(slot), updatedSlot)) {
                failAndClose(player, session, "bottom-debit-slot-failed");
                return;
            }
            auditStage(session, "bottom-credit-cursor");
            view.setCursor(updatedCursor);
            if (!sameItem(view.getCursor(), updatedCursor)) {
                failAndClose(player, session, "bottom-credit-cursor-failed");
                return;
            }
        }
        player.updateInventory();
        verifyConservation(player, session, view);
    }

    private void transferShift(InventoryView view, Player player, Session session,
            int rawSlot, int localSlot) {
        InventoryState before = readState(player, session, view);
        if (before == null || rawSlot < 0) {
            return;
        }
        InventoryState after = before.copy();
        int remaining;
        if (rawSlot < before.top().length) {
            ItemStack moving = before.top()[rawSlot];
            if (isEmpty(moving)) {
                return;
            }
            remaining = moveInto(moving, after.bottom(), 35, -1, -1,
                    session.sourceSlot(), session.source().getMaxStackSize());
            after.top()[rawSlot] = withAmount(moving, remaining);
        } else {
            if (localSlot < 0 || localSlot >= before.bottom().length
                    || localSlot == session.sourceSlot()) {
                return;
            }
            ItemStack moving = before.bottom()[localSlot];
            if (isEmpty(moving)
                    || !CraftItemStack.asNMSCopy(moving).getItem().canFitInsideContainerItems()) {
                return;
            }
            remaining = moveInto(moving, after.top(), 0, after.top().length, 1,
                    -1, session.display().getMaxStackSize());
            after.bottom()[localSlot] = withAmount(moving, remaining);
        }
        if (remaining != (rawSlot < before.top().length
                ? amount(before.top()[rawSlot]) : amount(before.bottom()[localSlot]))) {
            commitTransaction(player, session, view, before, after);
        }
    }

    private static int moveInto(ItemStack moving, ItemStack[] destination,
            int start, int end, int step, int excludedSlot, int inventoryLimit) {
        int remaining = moving.getAmount();
        int max = Math.min(moving.getMaxStackSize(), inventoryLimit);
        for (int slot = start; slot != end && remaining > 0; slot += step) {
            if (slot == excludedSlot || slot < 0 || slot >= destination.length) {
                continue;
            }
            ItemStack current = destination[slot];
            if (!isEmpty(current) && current.isSimilar(moving)) {
                int added = Math.min(remaining, Math.max(0, max - current.getAmount()));
                destination[slot] = withAmount(current, current.getAmount() + added);
                remaining -= added;
            }
        }
        for (int slot = start; slot != end && remaining > 0; slot += step) {
            if (slot == excludedSlot || slot < 0 || slot >= destination.length
                    || !isEmpty(destination[slot])) {
                continue;
            }
            int added = Math.min(remaining, max);
            destination[slot] = withAmount(moving, added);
            remaining -= added;
        }
        return remaining;
    }

    private void transferHotbar(InventoryClickEvent event, Player player, Session session) {
        InventoryView view = event.getView();
        InventoryState before = readState(player, session, view);
        if (before == null) {
            return;
        }
        int hotbarSlot = event.getClick() == ClickType.SWAP_OFFHAND ? 40 : event.getHotbarButton();
        if (hotbarSlot < 0 || hotbarSlot >= before.bottom().length
                || hotbarSlot == session.sourceSlot()) {
            return;
        }
        int rawSlot = event.getRawSlot();
        InventoryState after = before.copy();
        if (rawSlot >= 0 && rawSlot < before.top().length) {
            ItemStack intoBox = before.bottom()[hotbarSlot];
            if (!isEmpty(intoBox)
                    && !CraftItemStack.asNMSCopy(intoBox).getItem().canFitInsideContainerItems()) {
                return;
            }
            after.top()[rawSlot] = copyItem(intoBox);
            after.bottom()[hotbarSlot] = copyItem(before.top()[rawSlot]);
        } else {
            int localSlot = event.getSlot();
            if (localSlot < 0 || localSlot >= before.bottom().length
                    || localSlot == session.sourceSlot()) {
                return;
            }
            after.bottom()[localSlot] = copyItem(before.bottom()[hotbarSlot]);
            after.bottom()[hotbarSlot] = copyItem(before.bottom()[localSlot]);
        }
        commitTransaction(player, session, view, before, after);
    }

    private void swapWithCursor(InventoryClickEvent event, Player player, Session session) {
        InventoryView view = event.getView();
        InventoryState before = readState(player, session, view);
        if (before == null || isEmpty(before.cursor()) || event.getRawSlot() < 0) {
            return;
        }
        InventoryState after = before.copy();
        ItemStack oldSlot;
        if (event.getRawSlot() < before.top().length) {
            if (!CraftItemStack.asNMSCopy(before.cursor()).getItem().canFitInsideContainerItems()) {
                return;
            }
            oldSlot = before.top()[event.getRawSlot()];
            after.top()[event.getRawSlot()] = copyItem(before.cursor());
        } else {
            int slot = event.getSlot();
            if (slot < 0 || slot >= before.bottom().length || slot == session.sourceSlot()) {
                return;
            }
            oldSlot = before.bottom()[slot];
            after.bottom()[slot] = copyItem(before.cursor());
        }
        if (isEmpty(oldSlot)) {
            return;
        }
        after = new InventoryState(after.top(), after.bottom(), copyItem(oldSlot));
        commitTransaction(player, session, view, before, after);
    }

    private void collectToCursor(InventoryView view, Player player, Session session) {
        InventoryState before = readState(player, session, view);
        if (before == null || isEmpty(before.cursor())) {
            return;
        }
        InventoryState after = before.copy();
        int remaining = Math.max(0, before.cursor().getMaxStackSize() - before.cursor().getAmount());
        if (remaining == 0) {
            return;
        }
        for (int slot = 0; slot < after.top().length && remaining > 0; slot++) {
            ItemStack item = after.top()[slot];
            if (!isEmpty(item) && item.isSimilar(before.cursor())) {
                int taken = Math.min(remaining, item.getAmount());
                after.top()[slot] = withAmount(item, item.getAmount() - taken);
                remaining -= taken;
            }
        }
        for (int slot = 0; slot < after.bottom().length && remaining > 0; slot++) {
            if (slot == session.sourceSlot()) {
                continue;
            }
            ItemStack item = after.bottom()[slot];
            if (!isEmpty(item) && item.isSimilar(before.cursor())) {
                int taken = Math.min(remaining, item.getAmount());
                after.bottom()[slot] = withAmount(item, item.getAmount() - taken);
                remaining -= taken;
            }
        }
        int collected = before.cursor().getMaxStackSize() - before.cursor().getAmount() - remaining;
        if (collected > 0) {
            after = new InventoryState(after.top(), after.bottom(),
                    withAmount(before.cursor(), before.cursor().getAmount() + collected));
            commitTransaction(player, session, view, before, after);
        }
    }

    private void transferDrag(InventoryView view, Player player, Session session,
            Map<Integer, ItemStack> newItems, ItemStack oldCursor, ItemStack resultCursor) {
        InventoryState before = readState(player, session, view);
        if (before == null || !sameItem(before.cursor(), oldCursor)
                || isEmpty(before.cursor())) {
            return;
        }
        InventoryState after = before.copy();
        int totalAdded = 0;
        for (Map.Entry<Integer, ItemStack> entry : newItems.entrySet()) {
            int rawSlot = entry.getKey();
            ItemStack proposed = entry.getValue();
            ItemStack previous;
            if (rawSlot >= 0 && rawSlot < after.top().length) {
                previous = before.top()[rawSlot];
                after.top()[rawSlot] = copyItem(proposed);
            } else if (rawSlot >= after.top().length) {
                int localSlot = view.convertSlot(rawSlot);
                if (localSlot < 0 || localSlot >= after.bottom().length
                        || localSlot == session.sourceSlot()) {
                    return;
                }
                previous = before.bottom()[localSlot];
                after.bottom()[localSlot] = copyItem(proposed);
            } else {
                return;
            }
            if (isEmpty(proposed) || !proposed.isSimilar(before.cursor())
                    || (!isEmpty(previous) && !previous.isSimilar(before.cursor()))
                    || amount(proposed) <= amount(previous)) {
                return;
            }
            totalAdded += amount(proposed) - amount(previous);
        }
        if (totalAdded <= 0 || totalAdded > before.cursor().getAmount()
                || amount(resultCursor) != before.cursor().getAmount() - totalAdded
                || (!isEmpty(resultCursor) && !resultCursor.isSimilar(before.cursor()))) {
            return;
        }
        after = new InventoryState(after.top(), after.bottom(), copyItem(resultCursor));
        commitTransaction(player, session, view, before, after);
    }

    private InventoryState readState(Player player, Session session, InventoryView view) {
        if (!isSourceValid(session)) {
            failAndClose(player, session, "read-state-source-invalid");
            return null;
        }
        BlockStateMeta meta = (BlockStateMeta) session.source().getItem(session.sourceSlot()).getItemMeta();
        ShulkerBox box = (ShulkerBox) meta.getBlockState();
        ItemStack[] top = copyContents(box.getSnapshotInventory());
        for (int slot = 0; slot < top.length; slot++) {
            if (!sameItem(top[slot], session.display().getItem(slot))) {
                failAndClose(player, session, "read-state-display-desync-slot-" + slot);
                return null;
            }
        }
        return new InventoryState(top, copyContents(session.source()), copyItem(view.getCursor()));
    }

    private boolean commitTransaction(Player player, Session session, InventoryView view,
            InventoryState before, InventoryState after) {
        auditIntended(session, after);
        auditStage(session, "validate-planned-transaction");
        if (!sameItem(before.cursor(), view.getCursor()) || !isSourceValid(session)
                || !sameItem(before.bottom()[session.sourceSlot()], after.bottom()[session.sourceSlot()])
                || !validTransaction(before, after, session.sourceSlot(), session.source())) {
            failAndClose(player, session, "planned-transaction-invalid");
            return false;
        }

        boolean topChanged = false;
        ItemStack[] debitedTop = copyStacks(before.top());
        for (int slot = 0; slot < before.top().length; slot++) {
            if (!sameItem(before.top()[slot], after.top()[slot])) {
                if (!sameItem(before.top()[slot], session.display().getItem(slot))) {
                    failAndClose(player, session, "precommit-display-desync-slot-" + slot);
                    return false;
                }
                debitedTop[slot] = null;
                topChanged = true;
            }
        }
        boolean[] bottomChanged = new boolean[before.bottom().length];
        for (int slot = 0; slot < bottomChanged.length; slot++) {
            if (slot != session.sourceSlot()
                    && !sameItem(before.bottom()[slot], after.bottom()[slot])) {
                if (!sameItem(before.bottom()[slot], session.source().getItem(slot))) {
                    failAndClose(player, session, "precommit-player-slot-changed-" + slot);
                    return false;
                }
                bottomChanged[slot] = true;
            }
        }

        // Clear every changed source before writing any destination. A failed write loses items,
        // but cannot leave both the old source and a newly credited destination.
        auditStage(session, "debit-box-start");
        if (topChanged && !writeBoxContents(session, debitedTop)) {
            failAndClose(player, session, "debit-box-failed");
            return false;
        }
        if (topChanged) {
            auditStage(session, "debit-box-complete");
        }
        for (int slot = 0; slot < bottomChanged.length; slot++) {
            if (bottomChanged[slot]) {
                auditStage(session, "debit-player-slot-" + slot);
                session.source().setItem(slot, null);
                if (!isEmpty(session.source().getItem(slot))) {
                    failAndClose(player, session, "debit-player-slot-failed-" + slot);
                    return false;
                }
            }
        }
        boolean cursorChanged = !sameItem(before.cursor(), after.cursor());
        if (cursorChanged) {
            auditStage(session, "debit-cursor");
            view.setCursor(null);
            if (!isEmpty(view.getCursor())) {
                failAndClose(player, session, "debit-cursor-failed");
                return false;
            }
        }

        auditStage(session, "credit-box-start");
        if (topChanged && !writeBoxContents(session, after.top())) {
            failAndClose(player, session, "credit-box-failed");
            return false;
        }
        if (topChanged) {
            auditStage(session, "credit-box-complete");
        }
        for (int slot = 0; slot < bottomChanged.length; slot++) {
            if (bottomChanged[slot]) {
                auditStage(session, "credit-player-slot-" + slot);
                session.source().setItem(slot, after.bottom()[slot]);
                if (!sameItem(session.source().getItem(slot), after.bottom()[slot])) {
                    failAndClose(player, session, "credit-player-slot-failed-" + slot);
                    return false;
                }
            }
        }
        if (cursorChanged) {
            auditStage(session, "credit-cursor");
            view.setCursor(after.cursor());
            if (!sameItem(view.getCursor(), after.cursor())) {
                failAndClose(player, session, "credit-cursor-failed");
                return false;
            }
        }
        if (topChanged) {
            auditStage(session, "sync-display");
            session.display().setContents(copyStacks(after.top()));
        }
        player.updateInventory();
        return verifyConservation(player, session, view);
    }

    private boolean writeBoxContents(Session session, ItemStack[] contents) {
        ItemStack current = session.source().getItem(session.sourceSlot());
        if (!sameItem(current, session.expectedSource().get())) {
            return false;
        }
        ItemStack updated = current.clone();
        BlockStateMeta meta = (BlockStateMeta) updated.getItemMeta();
        ShulkerBox box = (ShulkerBox) meta.getBlockState();
        box.getSnapshotInventory().setContents(copyStacks(contents));
        meta.setBlockState(box);
        updated.setItemMeta(meta);
        session.source().setItem(session.sourceSlot(), updated);
        if (!sameItem(updated, session.source().getItem(session.sourceSlot()))) {
            return false;
        }
        session.expectedSource().set(updated.clone());
        return true;
    }

    private static boolean validTransaction(InventoryState before, InventoryState after,
            int sourceSlot, Inventory bottomInventory) {
        if (before.top().length != after.top().length || before.bottom().length != after.bottom().length) {
            return false;
        }
        for (int slot = 0; slot < after.top().length; slot++) {
            ItemStack item = after.top()[slot];
            if (!sameItem(item, before.top()[slot]) && !isEmpty(item)
                    && (item.getAmount() > item.getMaxStackSize()
                            || !CraftItemStack.asNMSCopy(item).getItem().canFitInsideContainerItems())) {
                return false;
            }
        }
        for (int slot = 0; slot < after.bottom().length; slot++) {
            ItemStack item = after.bottom()[slot];
            if (slot != sourceSlot && !sameItem(item, before.bottom()[slot]) && !isEmpty(item)
                    && item.getAmount() > Math.min(item.getMaxStackSize(), bottomInventory.getMaxStackSize())) {
                return false;
            }
        }
        Map<ItemStack, Integer> counts = new HashMap<>();
        countItems(counts, before, sourceSlot, 1);
        countItems(counts, after, sourceSlot, -1);
        return counts.values().stream().allMatch(count -> count == 0);
    }

    private static void countItems(Map<ItemStack, Integer> counts, InventoryState state,
            int sourceSlot, int sign) {
        for (ItemStack item : state.top()) {
            countItem(counts, item, sign);
        }
        for (int slot = 0; slot < state.bottom().length; slot++) {
            if (slot != sourceSlot) {
                countItem(counts, state.bottom()[slot], sign);
            }
        }
        countItem(counts, state.cursor(), sign);
    }

    private static void countItem(Map<ItemStack, Integer> counts, ItemStack item, int sign) {
        if (!isEmpty(item)) {
            ItemStack key = item.clone();
            key.setAmount(1);
            counts.merge(key, sign * item.getAmount(), Integer::sum);
        }
    }

    private static boolean sameItem(ItemStack first, ItemStack second) {
        if (isEmpty(first) || isEmpty(second)) {
            return isEmpty(first) && isEmpty(second);
        }
        return first.equals(second);
    }

    private static int amount(ItemStack item) {
        return isEmpty(item) ? 0 : item.getAmount();
    }

    private static ItemStack withAmount(ItemStack template, int amount) {
        if (amount <= 0) {
            return null;
        }
        ItemStack result = template.clone();
        result.setAmount(amount);
        return result;
    }

    private static boolean isEmpty(ItemStack item) {
        return item == null || item.getType() == Material.AIR || item.getAmount() <= 0;
    }

    private boolean isSourceValid(Session session) {
        ItemStack sourceItem = session.source().getItem(session.sourceSlot());
        if (!hasSessionMarker(sourceItem, session.id())
                || !sameItem(sourceItem, session.expectedSource().get())) {
            return false;
        }
        int matches = 0;
        for (int slot = 0; slot < session.source().getSize(); slot++) {
            if (hasSessionMarker(session.source().getItem(slot), session.id()) && ++matches > 1) {
                return false;
            }
        }
        return matches == 1;
    }

    private boolean hasSessionMarker(ItemStack item, String id) {
        return item != null && item.getAmount() == 1
                && item.getItemMeta() instanceof BlockStateMeta meta
                && meta.getBlockState() instanceof ShulkerBox
                && id.equals(meta.getPersistentDataContainer().get(sessionKey, PersistentDataType.STRING));
    }

    private boolean clearSessionMarker(Session session) {
        ItemStack item = session.source().getItem(session.sourceSlot());
        if (!hasSessionMarker(item, session.id())) {
            return false;
        }
        ItemStack updated = item.clone();
        BlockStateMeta meta = (BlockStateMeta) updated.getItemMeta();
        meta.getPersistentDataContainer().remove(sessionKey);
        updated.setItemMeta(meta);
        session.source().setItem(session.sourceSlot(), updated);
        return true;
    }

    private void retireSession(Player player, Session session, boolean markerShouldRemain) {
        session.display().clear();
        if (!clearSessionMarker(session) && markerShouldRemain) {
            failAndClose(player, session, "source-marker-clear-failed");
        }
    }

    private AuditLog.Snapshot captureAuditSnapshot(Session session, InventoryView view, boolean expected) {
        ItemStack sourceItem = expected ? session.expectedSource().get()
                : session.source().getItem(session.sourceSlot());
        ItemStack[] top = null;
        try {
            if (sourceItem != null && sourceItem.getItemMeta() instanceof BlockStateMeta meta
                    && meta.getBlockState() instanceof ShulkerBox box) {
                top = copyContents(box.getSnapshotInventory());
            }
        } catch (RuntimeException exception) {
            getLogger().warning("Could not capture box contents for audit: " + exception);
        }
        ItemStack[] bottom = copyContents(session.source());
        if (expected) {
            bottom[session.sourceSlot()] = copyItem(sourceItem);
        }
        return new AuditLog.Snapshot(top, bottom, view.getCursor());
    }

    private static void auditStage(Session session, String stage) {
        AuditLog.Trace trace = session.trace().get();
        if (trace != null) {
            trace.stage(stage);
        }
    }

    private static void rememberOperation(Session session, AuditLog.Trace trace) {
        synchronized (session.recentOperations()) {
            if (session.recentOperations().size() == 12) {
                session.recentOperations().removeFirst();
            }
            session.recentOperations().addLast(AuditLog.summarize(trace, session.expectedSource().get()));
        }
    }

    private static void auditIntended(Session session, InventoryState state) {
        AuditLog.Trace trace = session.trace().get();
        if (trace != null) {
            trace.intended = new AuditLog.Snapshot(state.top(), state.bottom(), state.cursor());
        }
    }

    private boolean verifyConservation(Player player, Session session, InventoryView view) {
        AuditLog.Trace trace = session.trace().get();
        if (trace == null || trace.before == null) {
            return true;
        }
        auditStage(session, "postcondition-check");
        AuditLog.Snapshot actual = captureAuditSnapshot(session, view, false);
        if (!isSourceValid(session) || !AuditLog.conserved(trace.before, actual, session.sourceSlot())) {
            failAndClose(player, session, "observed-item-count-mismatch");
            return false;
        }
        return true;
    }

    private void failAndClose(Player player, Session session, String reason) {
        if (!session.closing().compareAndSet(false, true)) {
            return;
        }
        auditStage(session, "failed:" + reason);
        try {
            List<AuditLog.TraceSummary> recent;
            synchronized (session.recentOperations()) {
                recent = List.copyOf(session.recentOperations());
            }
            auditLog.incident(player, session.id(), session.sourceSlot(), reason,
                    session.trace().get(), captureAuditSnapshot(session, player.getOpenInventory(), false),
                    session.expectedSource().get(), session.source().getItem(session.sourceSlot()),
                    session.display().getContents(), isSourceValid(session), recent);
        } catch (RuntimeException exception) {
            getLogger().log(java.util.logging.Level.SEVERE,
                    "Could not capture full incident " + reason + " for " + player.getUniqueId(), exception);
        }
        session.restorePrevious().set(false);
        player.getScheduler().run(this, task -> {
            if (sessions.get(player.getUniqueId()) == session) {
                player.closeInventory();
            }
        }, null);
    }

    @EventHandler
    private void onInventoryClose(InventoryCloseEvent event) {
        if (!(event.getPlayer() instanceof Player player)) {
            return;
        }
        Session session = sessions.get(player.getUniqueId());
        if (session != null && session.display() == event.getView().getTopInventory()) {
            sessions.remove(player.getUniqueId(), session);
            activeDisplays.remove(session.display(), session);
            pendingDrags.remove(player.getUniqueId());
            retireSession(player, session, true);
            if (session.restorePrevious().get()
                    && (event.getReason() == InventoryCloseEvent.Reason.PLAYER
                            || event.getReason() == InventoryCloseEvent.Reason.PLUGIN)) {
                reopenPreviousInventory(player, session.previousView());
            }
        }
    }

    private void reopenPreviousInventory(Player player, InventoryView previous) {
        if (previous.getType() == InventoryType.CRAFTING) {
            return;
        }
        player.getScheduler().run(this, task -> {
            if (!isEnabled() || !player.isOnline() || player.isDead()
                    || sessions.containsKey(player.getUniqueId())
                    || player.getOpenInventory().getType() != InventoryType.CRAFTING) {
                return;
            }
            if (previous.getType() == InventoryType.ENDER_CHEST) {
                player.openInventory(player.getEnderChest());
                return;
            }
            // These menus can contain generated result slots. Recreate an empty menu instead
            // of reopening a stale result from the old view.
            switch (previous.getType()) {
                case WORKBENCH -> { player.openWorkbench(null, true); return; }
                case ANVIL -> { player.openAnvil(null, true); return; }
                case SMITHING -> { player.openSmithingTable(null, true); return; }
                case CARTOGRAPHY -> { player.openCartographyTable(null, true); return; }
                case ENCHANTING -> { player.openEnchanting(null, true); return; }
                case GRINDSTONE -> { player.openGrindstone(null, true); return; }
                case LOOM -> { player.openLoom(null, true); return; }
                case STONECUTTER -> { player.openStonecutter(null, true); return; }
                default -> { }
            }
            Location location = previous.getTopInventory().getLocation();
            if (location == null && previous.getTopInventory().getHolder() instanceof DoubleChest doubleChest
                    && doubleChest.getLeftSide() instanceof Chest chest) {
                location = chest.getLocation();
            }
            if (location == null || location.getWorld() == null
                    || !location.getWorld().equals(player.getWorld())
                    || !Bukkit.isOwnedByCurrentRegion(location)) {
                return;
            }
            BlockState current = location.getBlock().getState();
            if (current instanceof Container container) {
                player.openInventory(container.getInventory());
            }
        }, null);
    }

    @EventHandler
    private void onPlayerQuit(PlayerQuitEvent event) {
        pendingDrags.remove(event.getPlayer().getUniqueId());
        Session session = sessions.remove(event.getPlayer().getUniqueId());
        if (session != null) {
            activeDisplays.remove(session.display(), session);
            retireSession(event.getPlayer(), session, true);
        }
    }

    @EventHandler
    private void onPlayerDeath(PlayerDeathEvent event) {
        pendingDrags.remove(event.getEntity().getUniqueId());
        Session session = sessions.remove(event.getEntity().getUniqueId());
        if (session == null) {
            return;
        }
        activeDisplays.remove(session.display(), session);
        retireSession(event.getEntity(), session, false);
        for (ItemStack drop : event.getDrops()) {
            clearMarkerOnCopy(drop, session.id());
        }
        for (ItemStack kept : event.getItemsToKeep()) {
            clearMarkerOnCopy(kept, session.id());
        }
    }

    private void clearMarkerOnCopy(ItemStack item, String id) {
        if (hasSessionMarker(item, id)) {
            BlockStateMeta meta = (BlockStateMeta) item.getItemMeta();
            meta.getPersistentDataContainer().remove(sessionKey);
            item.setItemMeta(meta);
        }
    }

    @EventHandler(ignoreCancelled = true, priority = EventPriority.LOW)
    private void onBlockPlace(BlockPlaceEvent event) {
        Session session = sessions.get(event.getPlayer().getUniqueId());
        if (session != null && hasSessionMarker(event.getItemInHand(), session.id())) {
            event.setCancelled(true);
            session.restorePrevious().set(false);
            event.getPlayer().closeInventory();
        }
    }

    @EventHandler(ignoreCancelled = true, priority = EventPriority.LOW)
    private void onPlayerMove(PlayerMoveEvent event) {
        Session session = sessions.get(event.getPlayer().getUniqueId());
        if (session != null) {
            session.restorePrevious().set(false);
            event.getPlayer().closeInventory();
        }
    }

}
