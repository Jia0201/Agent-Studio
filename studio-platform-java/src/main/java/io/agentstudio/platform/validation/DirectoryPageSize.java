package io.agentstudio.platform.validation;

/** Interactive workbench directories only. Background batches and event streams have separate limits. */
public final class DirectoryPageSize {
    public static final int DEFAULT = 12;
    public static final String DEFAULT_TEXT = Integer.toString(DEFAULT);
    public static final int MAX = 100;

    private DirectoryPageSize() {}
}
