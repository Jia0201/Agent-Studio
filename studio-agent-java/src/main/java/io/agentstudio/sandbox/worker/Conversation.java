package io.agentstudio.sandbox.worker;

/** A single engine instance per session. Never share one between sessions. */
interface Conversation extends AutoCloseable {
    String turn(String input) throws Exception;

    @Override
    default void close() throws Exception {}
}
