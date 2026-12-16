package io.agentstudio.sandbox.worker;

/** Fixed online entrypoint selected by the authorized isolation node. */
public final class ContainerSession {
    private ContainerSession() {}

    public static void main(String[] args) {
        try {
            ContainerProbe.requireGuest(args);
        } catch (Exception rejected) {
            System.err.println("SESSION_GUEST_REJECTED");
            System.exit(1);
            return;
        }
        SessionWorker.main(args);
    }
}
