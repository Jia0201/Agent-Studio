package io.agentstudio.platform.execution;

/** Isolate proposal and storage tests from the HTTP gateway tested by SkillBuilderRuntimeTest. */
public final class SkillGatewayFixture {
    private SkillGatewayFixture() {}

    public static void complete(BuilderRunRecords records) {
        records.scopedRuntime(false);
        records.submitted();
        records.reply();
        records.sandboxClosed();
    }
}
