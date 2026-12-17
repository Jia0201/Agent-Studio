package io.agentstudio.sandbox.worker;

import com.fasterxml.jackson.databind.node.ArrayNode;

/** A single engine instance per session. Never share one between sessions. */
interface Conversation extends AutoCloseable {
    String turn(String input) throws Exception;

    /** Completed native messages/events only. Never carry the callback or its capabilities. */
    ArrayNode checkpoint() throws Exception;

    void restore(ArrayNode history) throws Exception;

    @Override
    default void close() throws Exception {}
}
