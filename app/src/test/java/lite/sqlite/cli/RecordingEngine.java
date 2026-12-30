package lite.sqlite.cli;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

import lite.sqlite.server.queryengine.QueryEngineImpl;

/** Records which engine method got which text, and parses nothing. */
public class RecordingEngine extends QueryEngineImpl {

    public final List<String> calls = new ArrayList<>();

    public RecordingEngine(File directory) {
        super(directory);
    }

    @Override
    public TableDto doQuery(String sql) {
        calls.add("query:" + sql);
        return new TableDto(List.of("a"), List.of());
    }

    @Override
    public TableDto doUpdate(String sql) {
        calls.add("update:" + sql);
        return TableDto.forUpdateResult(0);
    }

    @Override
    public TableDto doCreateIndex(String sql) {
        calls.add("index:" + sql);
        return TableDto.forIndexResult("a");
    }
}
