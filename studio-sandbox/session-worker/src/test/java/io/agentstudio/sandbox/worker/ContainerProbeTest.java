package io.agentstudio.sandbox.worker;

import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class ContainerProbeTest {
    private static final String IDS = "\t10001\t10001\t10001\t10001";
    private static final List<String> STATUS = List.of("Uid:" + IDS, "Gid:" + IDS);
    private static final Set<String> LOOPBACK = Set.of("lo");

    @Test
    void requiresEveryIdentityAndMountCheck() {
        ContainerProbe.check(STATUS, LOOPBACK, true, "tmpfs", true, true);
        for (var status : List.of(List.of("Uid:" + IDS),
                List.of("Uid:\t10001\t0\t10001\t10001", "Gid:" + IDS))) {
            assertThrows(RuntimeException.class, () ->
                    ContainerProbe.check(status, LOOPBACK, true, "tmpfs", true, true));
        }
        assertThrows(IllegalStateException.class, () ->
                ContainerProbe.check(STATUS, LOOPBACK, false, "tmpfs", true, true));
        assertThrows(IllegalStateException.class, () ->
                ContainerProbe.check(STATUS, LOOPBACK, true, "ext4", true, true));
        assertThrows(IllegalStateException.class, () ->
                ContainerProbe.check(STATUS, LOOPBACK, true, "tmpfs", false, true));
        assertThrows(IllegalStateException.class, () ->
                ContainerProbe.check(STATUS, LOOPBACK, true, "tmpfs", true, false));
    }

    @Test
    void acceptsOnlyAnIsolatedLoopback() {
        assertThrows(IllegalStateException.class, () ->
                ContainerProbe.check(STATUS, Set.of("lo", "eth0"), true, "tmpfs", true, true));
        assertThrows(IllegalStateException.class, () ->
                ContainerProbe.check(STATUS, Set.of(), true, "tmpfs", true, true));
    }
}
