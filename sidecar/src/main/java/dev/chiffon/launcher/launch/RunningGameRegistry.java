package dev.chiffon.launcher.launch;

import com.google.gson.JsonArray;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import dev.chiffon.launcher.source.SourceRecord;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * In-memory, thread-safe registry of launching and running Minecraft processes keyed by {@code stage_id}.
 */
public final class RunningGameRegistry {
    public static final String STATE_LAUNCHING = SourceRecord.STATE_LAUNCHING;
    public static final String STATE_RUNNING = SourceRecord.STATE_RUNNING;
    public static final String STATE_EXITED = "EXITED";
    public static final String STATE_FAILED = "FAILED";

    public record RunningGameEntry(
            String stageId,
            String versionId,
            Long pid,
            String startedAt,
            String state,
            String logFile
    ) {
        public RunningGameEntry {
            Objects.requireNonNull(stageId, "stageId");
            Objects.requireNonNull(startedAt, "startedAt");
            Objects.requireNonNull(state, "state");
        }

        public JsonObject toJsonObject() {
            JsonObject obj = new JsonObject();
            obj.addProperty("stage_id", stageId);
            if (versionId == null) {
                obj.add("version_id", JsonNull.INSTANCE);
            } else {
                obj.addProperty("version_id", versionId);
            }
            if (pid == null) {
                obj.add("pid", JsonNull.INSTANCE);
            } else {
                obj.addProperty("pid", pid);
            }
            obj.addProperty("started_at", startedAt);
            obj.addProperty("state", state);
            if (logFile == null) {
                obj.add("log_file", JsonNull.INSTANCE);
            } else {
                obj.addProperty("log_file", logFile);
            }
            return obj;
        }
    }

    private final Object lock = new Object();
    private final Map<String, RunningGameEntry> entries = new LinkedHashMap<>();

    public boolean isActive(String stageId) {
        if (stageId == null) {
            return false;
        }
        synchronized (lock) {
            RunningGameEntry entry = entries.get(stageId);
            return entry != null && (STATE_LAUNCHING.equals(entry.state()) || STATE_RUNNING.equals(entry.state()));
        }
    }

    public Optional<RunningGameEntry> get(String stageId) {
        if (stageId == null) {
            return Optional.empty();
        }
        synchronized (lock) {
            return Optional.ofNullable(entries.get(stageId));
        }
    }

    public Optional<String> getActiveState(String stageId) {
        if (stageId == null) {
            return Optional.empty();
        }
        synchronized (lock) {
            RunningGameEntry entry = entries.get(stageId);
            if (entry == null) {
                return Optional.empty();
            }
            return Optional.of(entry.state());
        }
    }

    public RunningGameEntry put(RunningGameEntry entry) {
        Objects.requireNonNull(entry, "entry");
        synchronized (lock) {
            entries.put(entry.stageId(), entry);
            return entry;
        }
    }

    public Optional<RunningGameEntry> remove(String stageId) {
        if (stageId == null) {
            return Optional.empty();
        }
        synchronized (lock) {
            return Optional.ofNullable(entries.remove(stageId));
        }
    }

    public List<RunningGameEntry> replaceAll(List<RunningGameEntry> replacement) {
        Objects.requireNonNull(replacement, "replacement");
        synchronized (lock) {
            entries.clear();
            for (RunningGameEntry entry : replacement) {
                entries.put(entry.stageId(), entry);
            }
            return List.copyOf(entries.values());
        }
    }

    public List<RunningGameEntry> snapshot() {
        synchronized (lock) {
            return new ArrayList<>(entries.values());
        }
    }

    public JsonArray toJsonArray() {
        JsonArray arr = new JsonArray();
        for (RunningGameEntry entry : snapshot()) {
            arr.add(entry.toJsonObject());
        }
        return arr;
    }
}
