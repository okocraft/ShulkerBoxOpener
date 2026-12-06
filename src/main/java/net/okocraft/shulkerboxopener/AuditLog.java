package net.okocraft.shulkerboxopener;

import com.google.gson.JsonArray;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.logging.Level;

/** Synchronous, append-only incident log. An item is stored as complete Paper NBT bytes. */
final class AuditLog {

    static final class Snapshot {
        final ItemStack[] top;
        final ItemStack[] bottom;
        final ItemStack cursor;

        Snapshot(ItemStack[] top, ItemStack[] bottom, ItemStack cursor) {
            this.top = copy(top);
            this.bottom = copy(bottom);
            this.cursor = cursor == null ? null : cursor.clone();
        }

        private static ItemStack[] copy(ItemStack[] items) {
            if (items == null) {
                return null;
            }
            ItemStack[] result = items.clone();
            for (int slot = 0; slot < result.length; slot++) {
                if (result[slot] != null) {
                    result[slot] = result[slot].clone();
                }
            }
            return result;
        }
    }

    static final class Trace {
        final String id = UUID.randomUUID().toString();
        final String startedAt = Instant.now().toString();
        final String event;
        final String action;
        final String click;
        final int rawSlot;
        final int localSlot;
        final int hotbarButton;
        final boolean previouslyCancelled;
        final List<String> stages = new ArrayList<>();
        Snapshot before;
        Snapshot intended;
        RuntimeException exception;

        Trace(String event, String action, String click, int rawSlot, int localSlot,
                int hotbarButton, boolean previouslyCancelled) {
            this.event = event;
            this.action = action;
            this.click = click;
            this.rawSlot = rawSlot;
            this.localSlot = localSlot;
            this.hotbarButton = hotbarButton;
            this.previouslyCancelled = previouslyCancelled;
            stages.add("event-received");
        }

        void stage(String stage) {
            stages.add(stage);
        }
    }

    record TraceSummary(String time, String operationId, String event, String action,
            String click, int rawSlot, int localSlot, List<String> stages,
            String sourceNbtSha256) {
    }

    private final JavaPlugin plugin;
    private final Path path;

    AuditLog(JavaPlugin plugin) {
        this.plugin = plugin;
        this.path = plugin.getDataFolder().toPath().resolve("audit.jsonl");
    }

    void incident(Player player, String sessionId, int sourceSlot, String reason, Trace trace,
            Snapshot actual, ItemStack expectedSource, ItemStack actualSource, ItemStack[] display,
            boolean sourceValid, List<TraceSummary> recentOperations) {
        JsonObject record = new JsonObject();
        record.addProperty("time", Instant.now().toString());
        record.addProperty("reason", reason);
        record.addProperty("playerUuid", player.getUniqueId().toString());
        record.addProperty("playerName", player.getName());
        record.addProperty("sessionId", sessionId);
        record.addProperty("sourceSlot", sourceSlot);
        record.addProperty("sourceValid", sourceValid);
        record.addProperty("serverVersion", Bukkit.getVersion());
        Location location = player.getLocation();
        JsonObject where = new JsonObject();
        where.addProperty("world", location.getWorld() == null ? null : location.getWorld().getName());
        where.addProperty("x", location.getX());
        where.addProperty("y", location.getY());
        where.addProperty("z", location.getZ());
        record.add("location", where);

        if (trace != null) {
            JsonObject operation = new JsonObject();
            operation.addProperty("id", trace.id);
            operation.addProperty("event", trace.event);
            operation.addProperty("action", trace.action);
            operation.addProperty("click", trace.click);
            operation.addProperty("rawSlot", trace.rawSlot);
            operation.addProperty("localSlot", trace.localSlot);
            operation.addProperty("hotbarButton", trace.hotbarButton);
            operation.addProperty("previouslyCancelled", trace.previouslyCancelled);
            JsonArray stages = new JsonArray();
            trace.stages.forEach(stages::add);
            operation.add("stages", stages);
            if (trace.exception != null) {
                operation.addProperty("exception", trace.exception.toString());
                JsonArray frames = new JsonArray();
                for (StackTraceElement frame : trace.exception.getStackTrace()) {
                    frames.add(frame.toString());
                }
                operation.add("exceptionStack", frames);
            }
            record.add("operation", operation);
            record.add("before", snapshot(trace.before));
            record.add("intended", snapshot(trace.intended));
        }
        record.add("actual", snapshot(actual));
        record.add("expectedSource", item(expectedSource));
        record.add("actualSource", item(actualSource));
        record.add("visibleDisplay", slots(display));

        JsonArray stack = new JsonArray();
        for (StackTraceElement frame : Thread.currentThread().getStackTrace()) {
            if (frame.getClassName().startsWith("net.okocraft.shulkerboxopener.")
                    && !frame.getClassName().equals(AuditLog.class.getName())) {
                stack.add(frame.toString());
            }
        }
        record.add("pluginCallPath", stack);
        JsonArray history = new JsonArray();
        for (TraceSummary prior : recentOperations) {
            JsonObject entry = new JsonObject();
            entry.addProperty("time", prior.time());
            entry.addProperty("operationId", prior.operationId());
            entry.addProperty("event", prior.event());
            entry.addProperty("action", prior.action());
            entry.addProperty("click", prior.click());
            entry.addProperty("rawSlot", prior.rawSlot());
            entry.addProperty("localSlot", prior.localSlot());
            JsonArray priorStages = new JsonArray();
            prior.stages().forEach(priorStages::add);
            entry.add("stages", priorStages);
            entry.addProperty("sourceNbtSha256", prior.sourceNbtSha256());
            history.add(entry);
        }
        record.add("recentOperations", history);
        boolean comparable = trace != null && trace.before != null && actual != null
                && trace.before.top != null && actual.top != null;
        JsonArray observedDelta = delta(trace == null ? null : trace.before, actual, sourceSlot);
        record.addProperty("observedDeltaComparable", comparable);
        record.add("observedDelta", observedDelta);
        record.addProperty("observedOutcome", outcome(observedDelta, comparable));

        String line = record.toString() + System.lineSeparator();
        try {
            Files.createDirectories(path.getParent());
            byte[] bytes = line.getBytes(StandardCharsets.UTF_8);
            synchronized (this) {
                try (FileChannel channel = FileChannel.open(path,
                        StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.APPEND)) {
                    ByteBuffer buffer = ByteBuffer.wrap(bytes);
                    while (buffer.hasRemaining()) {
                        channel.write(buffer);
                    }
                    channel.force(true);
                }
            }
            plugin.getLogger().severe("Inventory incident " + reason + " for " + player.getName()
                    + " (" + player.getUniqueId() + "), operation "
                    + (trace == null ? "unknown" : trace.id) + "; full item NBT: " + path);
        } catch (IOException exception) {
            plugin.getLogger().log(Level.SEVERE,
                    "Could not write inventory incident file; full record follows: " + line, exception);
        }
    }

    static boolean conserved(Snapshot before, Snapshot after, int sourceSlot) {
        return before != null && after != null && before.top != null && after.top != null
                && tally(before, sourceSlot).equals(tally(after, sourceSlot));
    }

    static TraceSummary summarize(Trace trace, ItemStack source) {
        String hash = null;
        try {
            if (source != null) {
                hash = hex(MessageDigest.getInstance("SHA-256").digest(source.serializeAsBytes()));
            }
        } catch (RuntimeException | NoSuchAlgorithmException exception) {
            hash = "unavailable:" + exception.getClass().getSimpleName();
        }
        return new TraceSummary(trace.startedAt, trace.id, trace.event, trace.action,
                trace.click, trace.rawSlot, trace.localSlot, List.copyOf(trace.stages), hash);
    }

    private static JsonArray delta(Snapshot before, Snapshot after, int sourceSlot) {
        JsonArray entries = new JsonArray();
        if (before == null || after == null || before.top == null || after.top == null) {
            return entries;
        }
        Map<ItemStack, Integer> counts = tally(after, sourceSlot);
        tally(before, sourceSlot).forEach((key, amount) -> counts.merge(key, -amount, Integer::sum));
        counts.forEach((key, amount) -> {
            if (amount != 0) {
                JsonObject entry = new JsonObject();
                entry.addProperty("amount", amount);
                entry.add("item", item(key));
                entries.add(entry);
            }
        });
        return entries;
    }

    private static String outcome(JsonArray delta, boolean comparable) {
        if (!comparable) {
            return "UNKNOWN";
        }
        boolean gained = false;
        boolean lost = false;
        for (com.google.gson.JsonElement element : delta) {
            int amount = element.getAsJsonObject().get("amount").getAsInt();
            gained |= amount > 0;
            lost |= amount < 0;
        }
        if (gained && lost) {
            return "MIXED";
        }
        if (gained) {
            return "GAIN_OBSERVED";
        }
        if (lost) {
            return "LOSS_OBSERVED";
        }
        return "NO_COUNT_CHANGE_OBSERVED";
    }

    private static Map<ItemStack, Integer> tally(Snapshot state, int sourceSlot) {
        Map<ItemStack, Integer> result = new HashMap<>();
        for (ItemStack item : state.top) {
            addCount(result, item);
        }
        for (int slot = 0; slot < state.bottom.length; slot++) {
            if (slot != sourceSlot) {
                addCount(result, state.bottom[slot]);
            }
        }
        addCount(result, state.cursor);
        return result;
    }

    private static void addCount(Map<ItemStack, Integer> counts, ItemStack item) {
        if (item == null || item.getType() == Material.AIR || item.getAmount() <= 0) {
            return;
        }
        ItemStack key = item.clone();
        key.setAmount(1);
        counts.merge(key, item.getAmount(), Integer::sum);
    }

    private static com.google.gson.JsonElement snapshot(Snapshot state) {
        if (state == null) {
            return JsonNull.INSTANCE;
        }
        JsonObject object = new JsonObject();
        object.add("boxContents", slots(state.top));
        object.add("playerInventory", slots(state.bottom));
        object.add("cursor", item(state.cursor));
        return object;
    }

    private static com.google.gson.JsonElement slots(ItemStack[] items) {
        if (items == null) {
            return JsonNull.INSTANCE;
        }
        JsonArray result = new JsonArray();
        for (int slot = 0; slot < items.length; slot++) {
            if (items[slot] != null && items[slot].getType() != Material.AIR
                    && items[slot].getAmount() > 0) {
                JsonObject entry = new JsonObject();
                entry.addProperty("slot", slot);
                entry.add("item", item(items[slot]));
                result.add(entry);
            }
        }
        return result;
    }

    private static com.google.gson.JsonElement item(ItemStack stack) {
        if (stack == null || stack.getType() == Material.AIR || stack.getAmount() <= 0) {
            return JsonNull.INSTANCE;
        }
        JsonObject object = new JsonObject();
        object.addProperty("material", stack.getType().getKey().toString());
        object.addProperty("amount", stack.getAmount());
        try {
            byte[] nbt = stack.serializeAsBytes();
            object.addProperty("nbtBase64", Base64.getEncoder().encodeToString(nbt));
            object.addProperty("nbtSha256", hex(MessageDigest.getInstance("SHA-256").digest(nbt)));
        } catch (RuntimeException | NoSuchAlgorithmException exception) {
            object.addProperty("nbtSerializationError", exception.toString());
        }
        try {
            if (stack.hasItemMeta()) {
                object.addProperty("metaSnbt", stack.getItemMeta().getAsString());
            }
        } catch (RuntimeException exception) {
            object.addProperty("metaSnbtError", exception.toString());
        }
        return object;
    }

    private static String hex(byte[] bytes) {
        StringBuilder result = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) {
            result.append(Character.forDigit((value >>> 4) & 0xf, 16));
            result.append(Character.forDigit(value & 0xf, 16));
        }
        return result.toString();
    }
}
