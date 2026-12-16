package io.agentstudio.observability.persistence;

import static org.junit.jupiter.api.Assertions.*;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Set;
import org.junit.jupiter.api.Test;

class ObservationSchemaTest {
    @Test
    void requiresAllShardsAndAllDeclaredColumns() throws Exception {
        var columns = new HashMap<String, Set<String>>();
        try (var connection = IsolatedObservationDatabase.isolatedDatabase().getConnection();
                var rows = connection.getMetaData().getColumns(null, "public", "obs_%", "%")) {
            while (rows.next()) {
                columns.computeIfAbsent(rows.getString("TABLE_NAME"), k -> new HashSet<>())
                        .add(rows.getString("COLUMN_NAME"));
            }
        }
        assertEquals(110, columns.size());
        assertTrue(columns.keySet().containsAll(DetailSharding.DETAIL_TABLES));
        ObservationSchema.verifyColumns(columns);
        var last = columns.remove("obs_detail_99");
        assertThrows(IllegalStateException.class, () -> ObservationSchema.verifyColumns(columns));
        columns.put("obs_detail_99", last);
        assertTrue(last.remove("value"));
        assertThrows(IllegalStateException.class, () -> ObservationSchema.verifyColumns(columns));
    }
}
