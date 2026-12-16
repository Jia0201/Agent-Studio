package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;

import com.fasterxml.jackson.databind.JsonNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Set;
import java.util.function.Consumer;

/** Best-effort, display-only preview of the changes following the root reply string.
 * Decode one JSON scalar at a time; never expose the raw transport or an unknown field.
 * Only SkillBuilderProposal.answer can produce a usable document.
 */
final class SkillChangesPreview implements Consumer<String> {
    private enum State {
        COMMA, CHANGES, COLON, OBJECT, KEY, VALUE_COLON, VALUE, NEXT,
        FILE, PATH_KEY, PATH_COLON, PATH, SEPARATOR, CONTENT_KEY, CONTENT_COLON, CONTENT, END_FILE, NEXT_FILE, END
    }
    private static final Set<String> ALLOWED = Set.of("name", "description", "skillType", "entrypoint", "files");
    private final Set<String> fields = new HashSet<>(), paths = new HashSet<>();
    private final SkillBuilderProposal proposal;
    private final Consumer<JsonNode> sink;
    private final StringBuilder scalar = new StringBuilder(), file = new StringBuilder();
    private Consumer<String> filter;
    private State state = State.COMMA;
    private String field, path;
    private int size, emitted;
    private boolean quoted, escape;

    SkillChangesPreview(SkillBuilderProposal proposal, Consumer<JsonNode> sink) {
        this.proposal = proposal;
        this.sink = sink;
    }

    @Override public void accept(String chunk) {
        if (state == State.END) return;
        try {
            if (chunk.length() > 65536 - size) throw new IOException();
            size += chunk.length();
            for (int i = 0; i < chunk.length() && state != State.END; i++) {
                char c = chunk.charAt(i);
                if (quoted) {
                    if (!escape && c == '"') {
                        quoted = false;
                        if (state == State.CONTENT) flushContent(true);
                        else value(decode());
                    } else {
                        scalar.append(c);
                        escape = !escape && c == '\\';
                    }
                } else if (c == '"') {
                    quoted = true;
                } else if (c != ' ' && c != '\n' && c != '\r' && c != '\t') {
                    punctuation(c);
                }
            }
            if (state == State.CONTENT && quoted && !escape && !scalar.isEmpty()) flushContent(false);
        } catch (IOException | RuntimeException invalid) {
            // A malformed, sensitive or unsupported stream is never a failed or successful generation.
            state = State.END;
        }
    }

    private void punctuation(char c) throws IOException {
        state = switch (state) {
            case COMMA -> expect(c, ',', State.CHANGES);
            case COLON -> expect(c, ':', State.OBJECT);
            case OBJECT -> expect(c, '{', State.KEY);
            case KEY -> expect(c, '}', State.END);
            case VALUE_COLON -> expect(c, ':', State.VALUE);
            case VALUE -> "files".equals(field) ? expect(c, '[', State.FILE) : State.END;
            case FILE -> c == ']' ? State.NEXT : expect(c, '{', State.PATH_KEY);
            case PATH_COLON -> expect(c, ':', State.PATH);
            case SEPARATOR -> expect(c, ',', State.CONTENT_KEY);
            case CONTENT_COLON -> expect(c, ':', State.CONTENT);
            case END_FILE -> {
                if (c != '}') throw new IOException();
                send(file.substring(emitted), true);
                yield State.NEXT_FILE;
            }
            case NEXT_FILE -> c == ']' ? State.NEXT : expect(c, ',', State.FILE);
            case NEXT -> c == '}' ? State.END : expect(c, ',', State.KEY);
            default -> State.END;
        };
    }

    private static State expect(char actual, char expected, State next) throws IOException {
        if (actual != expected) throw new IOException();
        return next;
    }

    private String decode() throws IOException {
        String value = JSON.readValue("\"" + scalar + "\"", String.class);
        if (!StandardCharsets.UTF_8.newEncoder().canEncode(value)) throw new IOException();
        scalar.setLength(0);
        return value;
    }

    private void value(String raw) throws IOException {
        String value = SkillBuilderProposal.safe(raw);
        state = switch (state) {
            case CHANGES -> "changes".equals(value) ? State.COLON : State.END;
            case KEY -> {
                field = value;
                yield ALLOWED.contains(value) && fields.add(value) ? State.VALUE_COLON : State.END;
            }
            case VALUE -> {
                if ("files".equals(field) || value.length() > 500 || value.isBlank()
                        || ("name".equals(field) && value.codePointCount(0, value.length()) > 120))
                    throw new IOException();
                if ("skillType".equals(field) && !Set.of("script", "instruction").contains(value))
                    throw new IOException();
                if ("entrypoint".equals(field)) SkillRuntimeFiles.path(value);
                sink.accept(JSON.createObjectNode().put("field", field).put("value", value));
                yield State.NEXT;
            }
            case PATH_KEY -> "path".equals(value) ? State.PATH_COLON : State.END;
            case PATH -> {
                if (paths.size() >= 128) throw new IOException();
                proposal.checkPath(value, paths);
                path = value;
                file.setLength(0);
                emitted = 0;
                filter = SkillBuilderProposal.safePreview(part -> send(part, false), 50000);
                send("", false);
                yield State.SEPARATOR;
            }
            case CONTENT_KEY -> "content".equals(value) ? State.CONTENT_COLON : State.END;
            default -> State.END;
        };
    }

    private void flushContent(boolean complete) throws IOException {
        String part;
        try {
            part = decode();
        } catch (IOException incomplete) {
            // A Unicode escape or a surrogate pair can straddle two transport frames.
            if (complete || scalar.length() > 50000) throw incomplete;
            return;
        }
        if (file.length() + part.length() > 50000) throw new IOException();
        file.append(part);
        if (complete) {
            if (SkillBuilderProposal.safe(file.toString()).isBlank()) throw new IOException();
            state = State.END_FILE;
        } else filter.accept(part);
    }

    private void send(String text, boolean complete) {
        emitted += text.length();
        sink.accept(JSON.createObjectNode().put("path", path).put("text", text).put("complete", complete));
    }
}
