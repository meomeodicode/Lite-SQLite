package lite.sqlite.server.catalog;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import lite.sqlite.server.catalog.Catalog.ColumnDef;
import lite.sqlite.server.catalog.Catalog.TableDef;
import lite.sqlite.server.storage.record.DataType;
import lite.sqlite.testing.SimulatedDisk;

/**
 * T0.3 check A2: the catalog save survives a power loss. This closes the CLAUDE.md gap where
 * CatalogStoreTest still passed with the {@code force} removed. The reload after each crash uses
 * the real disk, so it sees only what reached it.
 */
@DisplayName("Catalog crash (SimulatedDisk, T0.3)")
class CatalogCrashTest {

    @TempDir
    Path dir;

    private SimulatedDisk disk;

    @BeforeEach
    void setUp() {
        disk = new SimulatedDisk();
    }

    @AfterEach
    void tearDown() throws IOException {
        disk.crash(); // releases durable handles
    }

    private static Catalog oneTable(String name) {
        return new Catalog(List.of(new TableDef(name,
                List.of(new ColumnDef("id", DataType.INTEGER, 4)), List.of())));
    }

    @Test
    @DisplayName("power loss right after save returns: reload sees the new catalog (fails if save drops its force)")
    void savedCatalogSurvivesPowerLoss() throws IOException {
        CatalogStore store = new CatalogStore(dir, disk);
        store.save(oneTable("old"));
        store.save(oneTable("new"));

        disk.crash();

        assertEquals(oneTable("new"), new CatalogStore(dir).load());
    }

    @Test
    @DisplayName("power loss before the rename: reload sees the old catalog, save reports failure")
    void powerLossBeforeRenameKeepsOld() throws IOException {
        new CatalogStore(dir, disk).save(oneTable("old"));
        CatalogStore crashing = new CatalogStore(dir, disk, () -> {
            try {
                disk.crash();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        });

        assertThrows(IOException.class, () -> crashing.save(oneTable("new")));

        assertEquals(oneTable("old"), new CatalogStore(dir).load());
    }
}
