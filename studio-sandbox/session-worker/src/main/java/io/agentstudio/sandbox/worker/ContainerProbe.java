package io.agentstudio.sandbox.worker;

import java.net.NetworkInterface;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/** Offline entrypoint. Both container modes must pass the same guest checks. */
public final class ContainerProbe {
    private ContainerProbe() {}

    public static void main(String[] args) {
        try {
            requireGuest(args);
        } catch (Exception failed) {
            System.err.println("SESSION_PROBE_GUEST_REJECTED");
            System.exit(1);
            return;
        }
        SessionProbe.main(args);
    }

    static void requireGuest(String[] args) throws Exception {
        if (!"Linux".equals(System.getProperty("os.name")) || args.length != 0) {
            throw new IllegalStateException();
        }
        Path temp = Path.of("/tmp");
        var tmpStore = Files.getFileStore(temp);
        var interfaces = NetworkInterface.networkInterfaces().map(NetworkInterface::getName)
                .collect(Collectors.toSet());
        check(Files.readAllLines(Path.of("/proc/self/status")), interfaces,
                Files.getFileStore(Path.of("/")).isReadOnly(), tmpStore.type(),
                !tmpStore.isReadOnly() && temp.equals(Path.of(System.getProperty("java.io.tmpdir"))),
                Files.notExists(Path.of("/var/run/docker.sock")));
    }

    static void check(List<String> status, Set<String> interfaces, boolean readOnlyRoot,
            String tmpType, boolean writableTemp, boolean noSocket) {
        if (!interfaces.equals(Set.of("lo")) || !readOnlyRoot || !"tmpfs".equals(tmpType)
                || !writableTemp || !noSocket) {
            throw new IllegalStateException();
        }
        // Linux reports real, effective, saved and filesystem IDs, in that order.
        for (String field : List.of("Uid:", "Gid:")) {
            String ids = status.stream().filter(line -> line.startsWith(field)).findFirst().orElseThrow();
            if (!ids.matches(field + "(\\s+10001){4}\\s*")) throw new IllegalStateException();
        }
    }
}
