package io.agentstudio.agent.runtime.pi;

import io.agentstudio.agent.runtime.pi.PiDatabase.Owner;
import io.agentstudio.agent.runtime.pi.PiSessionTree.Entry;
import io.agentstudio.agent.runtime.support.OpenAiCompatibleClient.ToolCall;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.TreeMap;

/** Offline import only. Legacy JSONL has no trusted tenant/agent information. */
public final class PiMigration {
    private PiMigration() {}

    record Source(Owner owner, String hash) {}
    record Plan(List<Source> sessions, long entries, String hash) {}

    private static String sha256(byte[] data) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
    }

    static Plan inspect(Path root) throws Exception {
        if (!Files.isDirectory(root) || Files.isSymbolicLink(root))
            throw new IllegalArgumentException("Invalid Pi backup directory");
        var files = new TreeMap<String, String>();
        var owners = new TreeMap<String, Owner>();
        var manifest = new StringBuilder();
        try (var paths = Files.list(root)) {
            for (Path file : paths.sorted().toList()) {
                if (Files.isSymbolicLink(file) || !Files.isRegularFile(file))
                    throw new IllegalArgumentException("Invalid Pi backup member");
                String name = file.getFileName().toString();
                byte[] raw = Files.readAllBytes(file);
                String hash = sha256(raw);
                manifest.append(name).append(' ').append(hash).append('\n');
                if ("owners.tsv".equals(name)) {
                    try (var reader = Files.newBufferedReader(file)) {
                        String line;
                        while ((line = reader.readLine()) != null) {
                            String[] fields = line.split("\t", -1);
                            if (fields.length != 4) throw new IllegalArgumentException("Invalid owner record");
                            var owner = new Owner(fields[0], fields[1], fields[2], fields[3]);
                            if (owners.putIfAbsent(owner.session(), owner) != null)
                                throw new IllegalArgumentException("Duplicate session scope");
                        }
                    }
                    if (!sha256(Files.readAllBytes(file)).equals(hash))
                        throw new IllegalArgumentException("Pi owner manifest changed");
                } else if (name.matches("[a-zA-Z0-9_-]{1,128}[.]jsonl")) {
                    files.put(name.substring(0, name.length() - 6), hash);
                } else throw new IllegalArgumentException("Unexpected file in Pi backup");
            }
        }
        if (!files.keySet().equals(owners.keySet()))
            throw new IllegalArgumentException("Pi ownership approval required");
        List<Source> sessions = new ArrayList<>();
        long count = 0;
        for (var owner : owners.values()) {
            Source source = new Source(owner, files.get(owner.session()));
            sessions.add(source);
            count += read(root, source).size();
        }
        return new Plan(List.copyOf(sessions), count,
                sha256(manifest.toString().getBytes(StandardCharsets.UTF_8)));
    }

    private static List<Entry> read(Path root, Source source) throws Exception {
        Path path = root.resolve(source.owner().session() + ".jsonl");
        if (Files.isSymbolicLink(path)) throw new IllegalArgumentException("Unexpected link");
        var bytes = Files.readAllBytes(path);
        if (!sha256(bytes).equals(source.hash())) throw new IllegalArgumentException("Snapshot changed");
        var text = StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString();
        var result = new ArrayList<Entry>();
        var seen = new HashSet<String>();
        for (var lines = text.lines().iterator(); lines.hasNext();) {
            Entry entry = PiDatabase.JSON.readValue(lines.next(), Entry.class);
            if (entry.id() == null || entry.id().isBlank() || entry.role() == null || entry.role().isBlank()
                    || (entry.parentId() != null && !seen.contains(entry.parentId())) || !seen.add(entry.id()))
                throw new IllegalArgumentException("Invalid Pi session branch");
            Instant.parse(entry.timestamp());
            var calls = new ArrayList<ToolCall>();
            for (var call : entry.toolCalls()) {
                calls.add(new ToolCall(call.id(), call.name(), PiDatabase.arguments(call).toString()));
            }
            result.add(new Entry(entry.id(), entry.parentId(), entry.role(), entry.content(),
                    entry.toolCallId(), entry.toolName(), List.copyOf(calls), entry.timestamp()));
        }
        if (result.isEmpty()) throw new IllegalArgumentException("Empty Pi history requires confirmation");
        return result;
    }

    static void apply(PiDatabase store, Path root, String digest, boolean empty) throws Exception {
        var plan = inspect(root);
        if (!plan.hash().equals(digest) || plan.sessions().isEmpty() != empty)
            throw new IllegalArgumentException("Approval and snapshot do not match");
        store.transaction(c -> {
            try (var q = c.prepareStatement("INSERT INTO pi_cutover "
                    + "(id,schema_version,source_sha256,session_count,entry_count) VALUES (?,1,?,?,?)")) {
                q.setLong(1, store.id());
                q.setString(2, plan.hash());
                q.setLong(3, plan.sessions().size());
                q.setLong(4, plan.entries());
                q.executeUpdate();
            }
            for (String table : List.of("pi_session", "pi_entry", "pi_tool_call", "pi_tool_argument")) {
                try (var stmt = c.createStatement(); var rows = stmt.executeQuery("SELECT 1 FROM " + table + " LIMIT 1")) {
                    if (rows.next()) throw new IllegalArgumentException("Nonempty target");
                }
            }
            for (var source : plan.sessions()) {
                var history = read(root, source);
                long key = store.create(c, source.owner());
                String leaf = null;
                for (var entry : history) {
                    store.move(c, key, leaf, entry.parentId());
                    store.append(c, key, entry);
                    leaf = entry.id();
                }
                var saved = store.load(c, source.owner());
                if (saved.key() != key || !history.equals(saved.entries()) || !leaf.equals(saved.leaf()))
                    throw new IllegalStateException("Pi import verification failed");
            }
            if (!plan.equals(inspect(root))) throw new IllegalArgumentException("Snapshot changed during import");
            return null;
        });
        store.verify(digest);
    }

    public static void main(String[] args) {
        try {
            if (args.length == 2 && "inspect".equals(args[0])) {
                var plan = inspect(Path.of(args[1]));
                System.out.printf("sessions=%d entries=%d sha256=%s%n",
                        plan.sessions().size(), plan.entries(), plan.hash());
            } else if (args.length == 3 && List.of("apply", "apply-empty").contains(args[0])) {
                try (var store = PiDatabase.connect(System.getenv())) {
                    apply(store, Path.of(args[1]), args[2], "apply-empty".equals(args[0]));
                }
                System.out.println("Pi migration verified");
            } else throw new IllegalArgumentException();
        } catch (Exception failure) {
            System.err.println("Pi migration unconfirmed. Check backup, scope, cutover marker and target before retry.");
            System.exit(1);
        }
    }
}
