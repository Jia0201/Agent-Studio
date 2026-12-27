package io.agentstudio.platform.validation;

import static io.agentstudio.platform.persistence.Jdbc.fail;

/** Shared by the Agent and Skill builders. This policy never authorizes execution or publication. */
public final class DraftMode {
    private DraftMode() {}

    public static boolean requiresConfirmation(String mode, boolean sensitive) {
        return switch (mode) {
            case "auto" -> false;
            case "smart" -> sensitive;
            case "step" -> true;
            default -> throw fail(400, "INVALID_BUILDER_MODE");
        };
    }
}
