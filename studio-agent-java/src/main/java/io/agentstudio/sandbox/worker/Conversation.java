package io.agentstudio.sandbox.worker;

/** A single engine instance per session. Never share one between sessions. */
interface Conversation extends AutoCloseable {
    String turn(String input) throws Exception;

    /** Completed native messages/events only. Never carry the callback or its capabilities. */
    ConversationCheckpoint checkpoint() throws Exception;

    void restore(ConversationCheckpoint checkpoint) throws Exception;

    @Override
    default void close() throws Exception {}
}
