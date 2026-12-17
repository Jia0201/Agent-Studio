package io.agentstudio.agent.runtime.pi;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.agentstudio.agent.runtime.support.OpenAiCompatibleClient;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * Pi-style branchable session tree with JDBC or legacy JSONL persistence, inspired by
 * badlogic/pi-mono (pi-coding-agent SessionManager) and MarcelLeon/pi-mono-java (pi-session).
 */
public final class PiSessionTree {
    private static final ObjectMapper JSON = new ObjectMapper();

    public record Entry(
            String id,
            String parentId,
            String role,
            String content,
            String toolCallId,
            String toolName,
            List<OpenAiCompatibleClient.ToolCall> toolCalls,
            String timestamp) {}

    private final String sessionId;
    private final Path jsonlPath;
    private final PiDatabase database;
    private final PiDatabase.Owner owner;
    private final long sessionKey;
    private final Map<String, Entry> entries = new LinkedHashMap<>();
    private String leafId;

    public PiSessionTree(String sessionId, Path storageDir) {
        this.sessionId = sessionId;
        this.jsonlPath = storageDir == null ? null : storageDir.resolve(sessionId + ".jsonl");
        this.database = null;
        this.owner = null;
        this.sessionKey = 0;
    }

    PiSessionTree(PiDatabase database, PiDatabase.Owner owner, boolean create) {
        this.sessionId = owner.session();
        this.jsonlPath = null;
        this.database = database;
        this.owner = owner;
        if (create) {
            sessionKey = database.transaction(c -> database.create(c, owner));
        } else {
            var saved = database.transaction(c -> database.load(c, owner));
            sessionKey = saved.key();
            for (Entry entry : saved.entries()) {
                if (entry.parentId() != null && !entries.containsKey(entry.parentId()))
                    throw new IllegalStateException("Incomplete Pi history");
                entries.put(entry.id(), entry);
            }
            if (saved.leaf() != null && !entries.containsKey(saved.leaf()))
                throw new IllegalStateException("Invalid Pi leaf");
            leafId = saved.leaf();
        }
    }

    void requireOwner(PiDatabase.Owner expected) {
        if (!expected.equals(owner)) throw new IllegalStateException("Pi session ownership mismatch");
    }

    public synchronized Entry append(
            String role,
            String content,
            String toolCallId,
            String toolName,
            List<OpenAiCompatibleClient.ToolCall> toolCalls) {
        String id = UUID.randomUUID().toString();
        Entry entry =
                new Entry(
                        id,
                        leafId,
                        role,
                        content,
                        toolCallId,
                        toolName,
                        toolCalls == null ? List.of() : List.copyOf(toolCalls),
                        Instant.now().toString());
        persist(entry);
        entries.put(id, entry);
        leafId = id;
        return entry;
    }

    /** Switches the active branch leaf to an earlier entry ID (Pi session-tree branching). */
    public synchronized void branchTo(String targetEntryId) {
        if (targetEntryId != null && !entries.containsKey(targetEntryId)) {
            throw new IllegalArgumentException("Unknown session tree entry: " + targetEntryId);
        }
        if (database != null) database.transaction(c -> {
            database.move(c, sessionKey, leafId, targetEntryId);
            return null;
        });
        this.leafId = targetEntryId;
    }

    public synchronized String leafId() {
        return leafId;
    }

    public String sessionId() {
        return sessionId;
    }

    /** Returns the native root-to-leaf chain, preserving entry IDs and tool call links. */
    public synchronized List<Entry> activeBranchEntries() {
        List<Entry> chain = new ArrayList<>();
        String cursor = leafId;
        while (cursor != null) {
            Entry entry = entries.get(cursor);
            if (entry == null) {
                throw new IllegalStateException("Incomplete Pi branch");
            }
            chain.add(entry);
            cursor = entry.parentId();
        }
        Collections.reverse(chain);
        return List.copyOf(chain);
    }

    /** Only for a fresh isolated worker. Never writes restored entries to a backing store. */
    public synchronized void restoreActiveBranch(List<Entry> chain) {
        if (database != null || jsonlPath != null || !entries.isEmpty()) throw new IllegalStateException();
        if (chain.isEmpty() || !"user".equals(chain.get(0).role())) throw new IllegalArgumentException();
        Map<String, Entry> restored = new LinkedHashMap<>();
        String parent = null;
        for (Entry entry : chain) {
            if (!Objects.equals(parent, entry.parentId()) || !UUID.fromString(entry.id()).toString().equals(entry.id())
                    || !Set.of("user", "assistant", "tool").contains(entry.role()) || entry.content() == null
                    || restored.containsKey(entry.id())) throw new IllegalArgumentException("Invalid Pi branch");
            Instant.parse(entry.timestamp());
            restored.put(entry.id(), new Entry(entry.id(), entry.parentId(), entry.role(), entry.content(),
                    entry.toolCallId(), entry.toolName(), List.copyOf(entry.toolCalls()), entry.timestamp()));
            parent = entry.id();
        }
        Entry last = restored.get(parent);
        if (!"assistant".equals(last.role()) || !last.toolCalls().isEmpty()) {
            throw new IllegalArgumentException("Incomplete Pi turn");
        }
        entries.putAll(restored);
        leafId = parent;
    }

    /** Reconstructs the linear conversation history from root to the active branch leaf. */
    public synchronized List<OpenAiCompatibleClient.ChatMessage> activeBranchMessages() {
        List<Entry> chain = activeBranchEntries();
        List<OpenAiCompatibleClient.ChatMessage> messages = new ArrayList<>(chain.size());
        for (Entry entry : chain) {
            messages.add(
                    new OpenAiCompatibleClient.ChatMessage(
                            entry.role(),
                            entry.content(),
                            entry.toolCallId(),
                            entry.toolName(),
                            entry.toolCalls()));
        }
        return messages;
    }

    public synchronized int size() {
        return entries.size();
    }

    private void persist(Entry entry) {
        if (database != null) {
            database.transaction(c -> {
                database.append(c, sessionKey, entry);
                return null;
            });
            return;
        }
        if (jsonlPath == null) {
            return;
        }
        try {
            Files.createDirectories(jsonlPath.getParent());
            String line = JSON.writeValueAsString(entry) + "\n";
            Files.writeString(
                    jsonlPath,
                    line,
                    StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.APPEND);
        } catch (IOException ignored) {
            // In-memory tree remains authoritative if optional disk log directory is read-only.
        }
    }
}
