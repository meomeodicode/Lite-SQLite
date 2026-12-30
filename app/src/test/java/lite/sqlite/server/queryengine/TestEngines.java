package lite.sqlite.server.queryengine;

import java.nio.file.Path;

import lite.sqlite.events.NoOpEventEmitter;
import lite.sqlite.events.api.EventEmitter;
import lite.sqlite.server.catalog.CatalogStore;
import lite.sqlite.server.storage.io.FileIOProvider;

/** Opens an engine whose every file goes through a test's provider. */
public final class TestEngines {

    private TestEngines() {
    }

    public static QueryEngineImpl open(Path directory, FileIOProvider io) {
        return open(directory, io, new NoOpEventEmitter());
    }

    public static QueryEngineImpl open(Path directory, FileIOProvider io, EventEmitter emitter) {
        return new QueryEngineImpl(directory.toFile(), emitter, new CatalogStore(directory, io), io);
    }
}
