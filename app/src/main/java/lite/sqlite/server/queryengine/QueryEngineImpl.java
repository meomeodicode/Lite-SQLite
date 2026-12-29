package lite.sqlite.server.queryengine;

import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import lite.sqlite.cli.RowAddress;
import lite.sqlite.cli.TableDto;
import lite.sqlite.events.NoOpEventEmitter;
import lite.sqlite.events.api.EventEmitter;
import lite.sqlite.events.model.MutationEvent;
import lite.sqlite.events.model.MutationOperation;
import lite.sqlite.server.Parser;
import lite.sqlite.server.catalog.Catalog;
import lite.sqlite.server.catalog.Catalog.ColumnDef;
import lite.sqlite.server.catalog.Catalog.IndexDef;
import lite.sqlite.server.catalog.Catalog.TableDef;
import lite.sqlite.server.catalog.CatalogStore;
import lite.sqlite.server.storage.record.Column;
import lite.sqlite.server.model.domain.clause.ComparisonOperator;
import lite.sqlite.server.model.domain.clause.DBConstant;
import lite.sqlite.server.model.domain.clause.DBPredicate;
import lite.sqlite.server.model.domain.clause.DBTerm;
import lite.sqlite.server.model.domain.commands.CreateIndexData;
import lite.sqlite.server.model.domain.commands.CreateTableData;
import lite.sqlite.server.model.domain.commands.DeleteData;
import lite.sqlite.server.model.domain.commands.InsertData;
import lite.sqlite.server.model.domain.commands.QueryData;
import lite.sqlite.server.model.domain.commands.UpdateData;
import lite.sqlite.server.parser.ParserImpl;
import lite.sqlite.server.scan.RORecordScan;
import lite.sqlite.server.scan.RORecordScanImpl;
import lite.sqlite.server.storage.Block;
import lite.sqlite.server.storage.BasicFileManager;
import lite.sqlite.server.storage.io.FileIO;
import lite.sqlite.server.storage.io.FileIOProvider;
import lite.sqlite.server.storage.io.RandomAccessFileIO;
import lite.sqlite.server.storage.Page;
import lite.sqlite.server.storage.buffer.BufferPool;
import lite.sqlite.server.storage.index.TableIndex;
import lite.sqlite.server.storage.table.RecordId;
import lite.sqlite.server.storage.table.Table;
import lite.sqlite.server.storage.record.DataType;
import lite.sqlite.server.storage.record.Record;
import lite.sqlite.server.storage.record.Schema;
import lite.sqlite.server.storage.record.SlottedRecordPage;
import lite.sqlite.server.storage.record.SlottedRecordPage.RecordWithSlot;
import lite.sqlite.server.wal.Recovery;
import lite.sqlite.server.wal.StatementContext;
import lite.sqlite.server.wal.WalEntry;
import lite.sqlite.server.wal.WalWriter;


public class QueryEngineImpl implements QueryEngine {
    
    private final Map<String,Table> tables = new ConcurrentHashMap<>();
    private final File dbDirectory;
    private final BufferPool bufferPool;
    private final BasicFileManager fileManager;
    private final FileIOProvider io;
    private final EventEmitter eventEmitter;
    private final CatalogStore catalogStore;
    /**
     * The write-ahead log; every INSERT, UPDATE and DELETE commits through it (slice A). Set once, in
     * the constructor; not final only because the pool's WAL-rule callback reads it.
     */
    private WalWriter wal;
    /** Held from before the first file is opened until close, so only one engine uses the directory (B09). */
    private final Closeable lock;

    /** What the last statement did; null (the default) until {@link #startTracing}. */
    private EngineTrace trace;
    /** The log's newest records from before this open, so a trace can show them. */
    private List<WalEntry> logBeforeOpen = List.of();

    static final String LOCK_FILE_NAME = "db.lock";

    /** B+tree max degree for new indexes; stored per index in the catalog, so changing it never affects old ones. */
    static final int DEFAULT_MAX_DEGREE = 100;

    /**
     * Creates a query engine backed by a local database directory and a fixed-size buffer pool.
     */
    public QueryEngineImpl() {
        this(new File("database"), new NoOpEventEmitter());
    }

    /**
     * Creates a query engine backed by the provided database directory and a fixed-size buffer pool.
     *
     * @param dbDirectory directory where table files are stored
     */
    public QueryEngineImpl(File dbDirectory) {
        this(dbDirectory, new NoOpEventEmitter());
    }

    public QueryEngineImpl(EventEmitter eventEmitter) {
        this(new File("database"), eventEmitter);
    }

    public QueryEngineImpl(File dbDirectory, EventEmitter eventEmitter) {
        this(dbDirectory, eventEmitter, new CatalogStore(dbDirectory.toPath()));
    }

    /**
     * Opens the engine on {@code dbDirectory}: catalog, recovery from the log, then the indexes.
     * Fails closed (throws, touches no file) when the catalog is unreadable or lists a table
     * whose .tbl file is missing (D-007), or when the log does not fit the tables (D-027). Tests
     * pass their own store to inject save failures.
     */
    QueryEngineImpl(File dbDirectory, EventEmitter eventEmitter, CatalogStore catalogStore) {
        this(dbDirectory, eventEmitter, catalogStore, RandomAccessFileIO.PROVIDER);
    }

    /** Test seam: table files go through {@code io}, so crash tests can pass a {@code SimulatedDisk} (T0.2). */
    QueryEngineImpl(File dbDirectory, EventEmitter eventEmitter, CatalogStore catalogStore, FileIOProvider io) {
        this.dbDirectory = dbDirectory;
        this.eventEmitter = Objects.requireNonNull(eventEmitter, "eventEmitter must not be null");
        this.catalogStore = Objects.requireNonNull(catalogStore, "catalogStore must not be null");
        this.io = Objects.requireNonNull(io, "io must not be null");
        this.lock = lockDatabase();
        this.fileManager = new BasicFileManager(dbDirectory, null, io);
        // The WAL rule goes through the log, which opens only after the catalog (below). Until then
        // no page carries a logged change (pageLSN 0); a page that did would be a bug, so fail loudly.
        this.bufferPool = new BufferPool(50, fileManager, lsn -> {
            WalWriter log = this.wal;
            if (log != null) {
                log.forceUpTo(lsn);
            } else if (lsn > 0) {
                throw new IllegalStateException("page with pageLSN " + lsn + " written before the WAL is open");
            }
        });
        try {
            Catalog catalog = loadCatalog();
            // After the catalog: a catalog that fails closed must leave the directory untouched (D-007).
            recover();
            // After recovery: an index or map built from the old pages would not know the recovered rows.
            buildIndexesAndFreeSpace(catalog);
        } catch (IOException e) {
            releaseAfterFailedOpen();
            throw new UncheckedIOException("Cannot open database " + dbDirectory + ": " + e.getMessage(), e);
        } catch (RuntimeException | Error e) {
            releaseAfterFailedOpen();
            throw e;
        }
    }

    private Closeable lockDatabase() {
        try {
            Files.createDirectories(dbDirectory.toPath());
            return io.lock(dbDirectory.toPath().resolve(LOCK_FILE_NAME));
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot lock database " + dbDirectory
                    + "; it may be already open: " + e.getMessage(), e);
        }
    }

    /**
     * Ends a failed write statement (D-024): restores the pages it changed and rebuilds the table's
     * indexes from the restored heap. A failure here is reported with the statement's own error, so
     * it is printed rather than thrown.
     */
    private void abort(StatementContext statement, Table table) {
        statement.abort();
        try {
            table.abortCleanup();
        } catch (IOException | RuntimeException e) {
            System.err.println("Index rebuild after abort failed for " + table.getTableName() + ": " + e.getMessage());
        }
    }

    /** Opens the log and applies the committed changes that the table files lack. */
    private void recover() throws IOException {
        WalWriter.ExistingLog log = WalWriter.read(io, dbDirectory.toPath().resolve(WalWriter.FILE_NAME));
        try {
            Set<String> tableFiles = new HashSet<>();
            for (String tableName : tables.keySet()) {
                tableFiles.add(tableName + ".tbl");
            }
            Recovery recovery = Recovery.check(log.contents(), tableFiles, fileManager); // changes nothing
            this.wal = log.start(); // forces the log, which must come before any page is written
            recovery.apply();
            List<WalEntry> old = log.entries();
            this.logBeforeOpen = List.copyOf(old.subList(Math.max(0, old.size() - EngineTrace.LOG_LINES), old.size()));
        } catch (IOException | RuntimeException e) {
            log.close();
            throw e;
        }
    }

    private void buildIndexesAndFreeSpace(Catalog catalog) throws IOException {
        for (TableDef def : catalog.tables()) {
            Table table = tables.get(def.name());
            for (IndexDef idx : def.indexes()) {
                try {
                    TableIndex<?> built = table.buildIndex(idx.name(), idx.columnName(), idx.unique(), idx.maxDegree());
                    table.addIndex(built);
                } catch (IOException | RuntimeException e) {
                    throw new IllegalStateException("Cannot rebuild index '" + idx.name() + "' on table '"
                            + def.name() + "': " + e.getMessage() + "; refusing to start", e);
                }
            }
            table.buildFreeSpaceMap();
        }
    }

    /** Creates the Table objects, still without indexes. */
    private Catalog loadCatalog() {
        Catalog catalog;
        try {
            catalog = catalogStore.load();
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot read catalog in " + dbDirectory
                    + "; refusing to start with an empty catalog", e);
        }

        for (TableDef def : catalog.tables()) {
            // Check before anything opens the file: opening creates it (memo gotcha 1).
            Path tableFile = tableFile(def.name());
            if (!Files.exists(tableFile)) {
                throw new IllegalStateException("Catalog lists table '" + def.name() + "' but its file "
                        + tableFile + " is missing; refusing to start");
            }
            Schema schema = new Schema();
            for (ColumnDef column : def.columns()) {
                schema.addColumn(column.name(), column.type(), column.maxLength());
            }
            Table table = new Table(schema, bufferPool, def.name(), fileManager);
            tables.put(def.name(), table);
        }

        warnAboutOrphans();
        return catalog;
    }

    /** Closes the log and the .tbl handles without flushing (a failed open must not write any page), then the lock. */
    private void releaseAfterFailedOpen() {
        try (Closeable heldLock = lock; Closeable log = wal; Closeable tableFiles = fileManager::close) {
            // closed in reverse order, the lock last
        } catch (Exception closeFailure) {
            System.err.println("WARNING: could not release files after failed open: " + closeFailure.getMessage());
        }
    }

    private void warnAboutOrphans() {
        File[] files = dbDirectory.listFiles((dir, name) -> name.endsWith(".tbl"));
        if (files == null) {
            return;
        }
        for (File file : files) {
            String name = file.getName().substring(0, file.getName().length() - ".tbl".length());
            if (!tables.containsKey(name)) {
                System.err.println("WARNING: " + file + " has no catalog entry; it is not loaded and is left untouched");
            }
        }
    }

    /** Starts recording what each statement does, for {@link #snapshot}. Off by default: only a display needs it. */
    public void startTracing() {
        trace = new EngineTrace(logBeforeOpen);
        bufferPool.setPinListener(trace::pinned);
        wal.setAppendListener(trace::logged);
    }

    /** The engine now and the last statement's trace. Reads no page. */
    public EngineSnapshot snapshot() {
        if (trace == null) {
            throw new IllegalStateException("call startTracing() first");
        }
        return trace.snapshot(bufferPool, tables.values());
    }

    private void beginTrace() {
        if (trace != null) {
            trace.begin();
        }
    }

    private void traceAccess(Table table, TableIndex<?> index) throws IOException {
        if (trace != null) {
            trace.accessed(table.getTableName(), index == null ? null : index.getIndexName(),
                    fileManager.getBlockCount(table.getTableName() + ".tbl"));
        }
    }

    void setLogSizeLimitForTest(long bytes) {
        wal.setSizeLimit(bytes);
    }

    /** Test seam: the live Table object, so E2E tests can see index state the SQL surface hides. */
    Table tableForTest(String tableName) {
        return tables.get(tableName);
    }

    private Path tableFile(String tableName) {
        return dbDirectory.toPath().resolve(tableName + ".tbl");
    }

    /**
     * Executes a SQL query command (for example, SELECT) and returns tabular output.
     *
     * @param sql SQL query text
     * @return query result table or an error table
     */
    @Override
    public TableDto doQuery(String sql) {
        beginTrace();
        try {
            Parser parser = new ParserImpl(sql);
            Object command = parser.queryCmd();
            
            if (command instanceof QueryData) {
                return executeSelect((QueryData) command);
            } else {
                return TableDto.forError("Invalid query command");
            }
        } catch (Exception e) {
            return TableDto.forError("Query error: " + e.getMessage());
        }
    }

    /**
     * Executes a SQL update command (CREATE TABLE, INSERT, UPDATE, DELETE).
     *
     * @param sql SQL update text
     * @return update result table or an error table
     */
    @Override
    public TableDto doUpdate(String sql) {
        beginTrace();
        try {
            Parser parser = new ParserImpl(sql);
            Object command = parser.updateCmd();
            
            if (command instanceof CreateTableData) {
                return executeCreateTable((CreateTableData) command);
            } else if (command instanceof InsertData) {
                return executeInsert((InsertData) command);
            } else if (command instanceof UpdateData) {
                return executeUpdate((UpdateData) command);
            } else if (command instanceof DeleteData) {
                return executeDelete((DeleteData) command);
            } else {
                return TableDto.forError("Unknown update command");
            }
        } catch (Exception e) {
            return TableDto.forError("Update error: " + e.getMessage());
        }
    }

    /**
     * Executes a SQL CREATE INDEX command.
     *
     * @param sql SQL index creation text
     * @return index creation result table or an error table
     */
    @Override
    public TableDto doCreateIndex(String sql) {
        beginTrace();
        try {
            Parser parser = new ParserImpl(sql);
            Object command = parser.indexCmd();
            
            if (command instanceof CreateIndexData) {
                return executeCreateIndex((CreateIndexData) command);
            } else {
                return TableDto.forError("Unknown update command");
            }
        } catch (Exception e) {
            return TableDto.forError("Update error: " + e.getMessage());
        }
    }

    public void emitUpdateEvents(MutationEvent mutationEvent) {
        if (mutationEvent == null) {
            throw new IllegalArgumentException("mutationEvent must not be null");
        }

        try {
            eventEmitter.emit(mutationEvent);
        } catch (IOException | RuntimeException e) {
            // The mutation is already durable: an error here would make the client retry it (FR-010).
            System.err.println("Failed to emit mutation event: " + e.getMessage());
        }
    }
    
    private void emitMutationResultEvent(String tableName, MutationOperation operation, int rowsAffected) {
        MutationEvent event = MutationEvent.forMutationResult(tableName, operation, rowsAffected);
        emitUpdateEvents(event);
    }

    /**
     * Builds an index on a table column using command data produced by the parser.
     *
     * @param command parsed CREATE INDEX command data
     * @return index creation result or an error table
     */
    private TableDto executeCreateIndex(CreateIndexData command) {
        
        String columnName = command.getFieldname();
        String indexName = command.getIdxname();
        String tableName = command.getTblname();
        boolean isUnique = command.isUnique(); 
        
        if (!tables.containsKey(tableName)) {
            return TableDto.forError("Table '" + tableName + "' does not exist");
        }
        
        Table table = tables.get(tableName);
        
        Schema schema = table.getSchema();
        int columnIndex = schema.getColumnIndex(columnName);
        if (columnIndex == -1) {
            return TableDto.forError("Column '" + columnName + "' does not exist in table '" + tableName + "'");
        }
        
        try {
            // build, commit (save), then publish.
            TableIndex<?> newIndex = table.buildIndex(indexName, columnName, isUnique, DEFAULT_MAX_DEGREE);
            catalogStore.save(catalogWithIndex(tableName, newIndex));
            table.addIndex(newIndex);
            return TableDto.forIndexResult(newIndex.getColumnName());

        } catch (Exception e) {
            return TableDto.forError("Error creating index: " + e.getMessage());
        }
    }

    /**
     * Executes a SELECT command by collecting candidate records, applying predicates,
     * projecting selected columns, and returning the final result table.
     *
     * @param queryData parsed query command
     * @return result table containing selected columns and rows, or an error table
     */
    private TableDto executeSelect(QueryData queryData)
    {
        String tableName = queryData.getTable();
        
        if (!tables.containsKey(tableName)) {
            return TableDto.forError("Table" + tableName + "doesn't exist");
        }

        Table table = tables.get(tableName);
        Schema selectedSchema = table.getSchema();
        List<String> selectedColumns = queryData.getFields();

        if (Boolean.TRUE.equals(queryData.getSelectAll())) {
            selectedColumns = selectedSchema.getColumnNames();
        }

        if  (selectedColumns.isEmpty()) {
            return TableDto.forError("Table" + tableName + "has no fields");
        }

        try {
            //search candidates index
            List<Record> candidateRecords = getCandidateRecords(table, queryData.getPredicate());

            //filter the candidates 
            List<Record> filteredRows = (candidateRecords.isEmpty())?candidateRecords:applyWhereFilter(selectedSchema, candidateRecords, queryData.getPredicate());
            List<Integer> columnIndexes = new ArrayList<>();
        
            for (String columnName: selectedColumns) {
                int columnIdx = selectedSchema.getColumnIndex(columnName);
                columnIndexes.add(columnIdx);
            }

            List<List<String>> resultRows = new ArrayList<>();
            List<RowAddress> addresses = new ArrayList<>();
            for (Record record : filteredRows) {
                List<String> resultRow = new ArrayList<>();
                Object[] values = record.getValues();
                
                for (int colIndex : columnIndexes) {
                    Object value = (colIndex < values.length) ? values[colIndex] : null;
                    resultRow.add(value != null ? value.toString() : "NULL");
                }
                resultRows.add(resultRow);
                addresses.add(new RowAddress(record.getBlock().getBlockNum(), record.getSlot()));
        }
        
        TableDto result = new TableDto(selectedColumns, resultRows);
        result.setRowAddresses(addresses);
        return result;
        
    } catch (Exception e) {
        return TableDto.forError("Error executing SELECT: " + e.getMessage());
    }
    }

    /**
     * Retrieves candidate records for a predicate, attempting index lookup for simple
     * equality predicates and falling back to full table scan when needed.
     *
     * @param table source table
     * @param predicate optional query predicate
     * @return candidate record list (possibly empty)
     */
    private List<Record> getCandidateRecords(Table table, DBPredicate predicate) {
        
        try {
            if (predicate != null && predicate.getTerms().size() == 1) {
                DBTerm term = predicate.getTerms().get(0);
                
                if (term.getOperator() == ComparisonOperator.EQUALS) {

                    // Get all terms and prepare for search
                    String columnName = term.getLhsField();
                    TableIndex<?> index = table.findIndexForColumn(columnName);
                    Object valueObj = term.getRhsConstant().getVal();
                    
                    if (valueObj == null) {
                        throw new IllegalArgumentException("Null value after equality");
                    }
                    
                    if (index != null) {
                        traceAccess(table, index);

                        Comparable searchValue = (Comparable) valueObj;
                        if (index.isUnique()) {
                            RecordId rid = searchInIndex(index, searchValue);
                            if (rid != null) {
                            
                                Record record = table.getRecord(rid);
                                return record != null ? Arrays.asList(record) : new ArrayList<>();
                            }
                            return new ArrayList<>(); // No match found
                        }

                        List<RecordId> rids = searchAllInIndex(index, searchValue);
                        if (!rids.isEmpty()) {
                            List<Record> indexedRecords = new ArrayList<>();
                            for (RecordId rid : rids) {
                                Record record = table.getRecord(rid);
                                if (record != null) {
                                    indexedRecords.add(record);
                                }
                            }
                            return indexedRecords;
                        }
                        return new ArrayList<>();
                    }
                }
            }
            // Fallback to full table scan if no index can be used
            traceAccess(table, null);
            List<Record> records = new ArrayList<>();
            for (Record record : table) {
                records.add(record);
            }
            return records;
        }
        catch (Exception e) {
            e.printStackTrace();
            // Fallback to table scan on error
            List<Record> records = new ArrayList<>();
            for (Record record : table) {
                records.add(record);
            }
            return records;
        }
    }

    /**
     * Helper method for type-safe index searching
     */
    @SuppressWarnings("unchecked")
    private <K extends Comparable<K>> RecordId searchInIndex(TableIndex<?> index, Comparable value) {
        // Safe cast because we know K extends Comparable<K>
        return ((TableIndex<K>) index).search((K) value);
    }

    /**
     * Helper method for type-safe non-unique index search.
     *
     * @param index target index
     * @param value lookup key
     * @param <K> key type
     * @return all matching record ids, possibly empty
     */
    @SuppressWarnings("unchecked")
    private <K extends Comparable<K>> List<RecordId> searchAllInIndex(TableIndex<?> index, Comparable value) {
        return ((TableIndex<K>) index).searchAll((K) value);
    }

    /**
     * Applies WHERE predicate terms to a list of records.
     *
     * @param selectedSchema schema used to resolve field names in predicate terms
     * @param rows input rows to filter
     * @param predicate optional WHERE predicate
     * @return filtered rows; returns input rows unchanged when predicate is empty
     */
    private List<Record> applyWhereFilter(Schema selectedSchema, List<Record> rows, DBPredicate predicate) {

        if (predicate == null || predicate.getTerms() == null || predicate.getTerms().isEmpty()) {
            return rows;
        }   

        List<Record> filteredRows = new ArrayList<>();
        for (Record row: rows) {
            RORecordScan recordScan = new RORecordScanImpl(row, selectedSchema);
            boolean matchesAllTerms = true;

            for (DBTerm term : predicate.getTerms()) {
                if (!term.isSatisfied(recordScan)) {
                    matchesAllTerms = false;
                    break;
                }
            }
            
            if (matchesAllTerms) {
                filteredRows.add(row);
            }
        }
        return filteredRows;
    }

    /**
     * Evaluates a predicate against a single record, defaulting to true when no
     * predicate terms are supplied.
     *
     * @param schema record schema
     * @param record record to evaluate
     * @param predicate predicate to apply
     * @return true when record satisfies predicate (or predicate is empty)
     */
    private boolean matchesPredicate(Schema schema, Record record, DBPredicate predicate) {
        if (predicate == null || predicate.getTerms() == null || predicate.getTerms().isEmpty()) {
            return true;
        }
        RORecordScan recordScan = new RORecordScanImpl(record, schema);
        return predicate.isSatisfied(recordScan);
    }

    /**
     * Creates a table: the .tbl file first (the data), then the catalog save (the commit
     * point), then the in-memory map (D-007). A failure before the save leaves at most an
     * all-zero orphan file, which the next CREATE of the same name reuses.
     *
     * @param createData parsed CREATE TABLE command data
     * @return update result table or an error table
     */
    private TableDto executeCreateTable(CreateTableData createData) {
        String tableName = createData.getTableName();

        // The catalog (loaded into the map) is the only answer to "does it exist" (D-007).
        if (tables.containsKey(tableName)) {
            return TableDto.forError("Table '" + tableName + "' already exists");
        }

        try {
            Path tableFile = tableFile(tableName);
            if (Files.exists(tableFile)) {
                if (!isAllZero(tableFile)) {
                    return TableDto.forError("Cannot create table '" + tableName + "': " + tableFile
                            + " exists with data but has no catalog entry; inspect or remove it by hand");
                }
                try (FileIO orphan = io.open(tableFile)) {
                    orphan.truncate(0);
                }
            }

            Schema newSchema = createData.getSchemaPresentation().convertToSchema();
            Table newTable = new Table(newSchema, bufferPool, tableName, fileManager);
            fileManager.initializePhysicalTable(newTable);
            newTable.buildFreeSpaceMap();

            catalogStore.save(catalogWith(tableName, newSchema));

            tables.put(tableName, newTable);
            return TableDto.forUpdateResult(0);
        } catch (Exception e) {
            e.printStackTrace();
            return TableDto.forError("Error creating table: " + e.getMessage());
        }
    }

    /** The catalog as it would be with one more table; existing tables keep their index definitions. */
    private Catalog catalogWith(String newName, Schema newSchema) {
        List<TableDef> defs = new ArrayList<>();
        for (Map.Entry<String, Table> entry : tables.entrySet()) {
            Table table = entry.getValue();
            defs.add(toTableDef(entry.getKey(), table.getSchema(), table.getIndexes()));
        }
        defs.add(toTableDef(newName, newSchema, List.of()));
        defs.sort(Comparator.comparing(TableDef::name));
        return new Catalog(defs);
    }

    /** The catalog as it would be with {@code newIndex} added to {@code tableName}; memory is not touched. */
    private Catalog catalogWithIndex(String tableName, TableIndex<?> newIndex) {
        List<TableDef> defs = new ArrayList<>();
        for (Map.Entry<String, Table> entry : tables.entrySet()) {
            Table table = entry.getValue();
            List<TableIndex<?>> indexes = table.getIndexes();
            if (entry.getKey().equals(tableName)) {
                indexes.add(newIndex);
            }
            defs.add(toTableDef(entry.getKey(), table.getSchema(), indexes));
        }
        defs.sort(Comparator.comparing(TableDef::name));
        return new Catalog(defs);
    }

    private static TableDef toTableDef(String name, Schema schema, List<TableIndex<?>> indexes) {
        List<ColumnDef> columns = new ArrayList<>();
        for (Column column : schema.getColumns()) {
            columns.add(new ColumnDef(column.getName(), column.getType(), column.getMaxLength()));
        }
        List<IndexDef> indexDefs = new ArrayList<>();
        for (TableIndex<?> index : indexes) {
            indexDefs.add(new IndexDef(index.getIndexName(), index.getColumnName(), index.isUnique(), index.getMaxDegree()));
        }
        return new TableDef(name, columns, List.copyOf(indexDefs));
    }

    private static boolean isAllZero(Path file) throws IOException {
        byte[] buffer = new byte[Page.PAGE_SIZE];
        try (InputStream in = Files.newInputStream(file)) {
            int read;
            while ((read = in.read(buffer)) != -1) {
                for (int i = 0; i < read; i++) {
                    if (buffer[i] != 0) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    /**
     * Inserts one record into a target table after validating fields and converting
     * values to schema-compatible types.
     *
     * @param insertData parsed INSERT command data
     * @return update result table or an error table
     */
    private TableDto executeInsert(InsertData insertData) {
        String tableName = insertData.getTableName();
        
        if (!tables.containsKey(tableName)) {
            return TableDto.forError("Table '" + tableName + "' does not exist");
        }
        
        Table table = tables.get(tableName);
        Schema schema = table.getSchema();
        List<String> schemaFields = schema.getColumnNames();
        List<String> insertFields = insertData.getFields();
        List<DBConstant> insertValues = insertData.getValues();
        
        try {
            Object[] recordData = new Object[schemaFields.size()];
            
            for (int i = 0; i < insertFields.size(); i++) {
                String fieldName = insertFields.get(i);
                int schemaIndex = schemaFields.indexOf(fieldName);
                
                if (schemaIndex == -1) {
                    return TableDto.forError("Column '" + fieldName + "' does not exist");
                }
                
                DBConstant value = insertValues.get(i);
                Object convertedValue = convertValueToSchemaType(value, schema.getColumn(schemaIndex).getType());
                recordData[schemaIndex] = convertedValue;
            }
            
            Record record = new Record(recordData);

            StatementContext statement = new StatementContext(wal, bufferPool, table::refreshFreeSpace);
            try {
                table.insertRecord(record, statement);
                statement.commit(); // the commit point: COMMIT record forced (FR-002)
            } catch (Exception e) {
                abort(statement, table);
                throw e;
            }
            emitMutationResultEvent(tableName, MutationOperation.INSERT, 1);

            return TableDto.forUpdateResult(1);
        } catch (Exception e) {
            e.printStackTrace(); // Print stack trace for better debugging
            return TableDto.forError("Error inserting record: " + e.getMessage());
        }
    }


    /**
     * Updates records that satisfy the command predicate.
     *
     * @param updateData parsed UPDATE command data
     * @return update result table or an error table
     */
    private TableDto executeUpdate(UpdateData updateData) {
        String tableName = updateData.getTableName();
        if (!tables.containsKey(tableName)) {
            return TableDto.forError("Table '" + tableName + "' does not exist");
        }

        List<String> fields = updateData.getFields();
        List<DBConstant> values = updateData.getValues();
        if (fields == null || values == null || fields.isEmpty()) {
            return TableDto.forError("UPDATE requires at least one field assignment");
        }

        if (fields.size() != values.size()) {
            return TableDto.forError("UPDATE field/value assignment count does not match");
        }

        Table table = tables.get(tableName);
        Schema schema = table.getSchema();
        List<Integer> columnIndexes = new ArrayList<>();

        try {
            for (String field : fields) {
                int columnIndex = schema.getColumnIndex(field);
                if (columnIndex == -1) {
                    return TableDto.forError("Column '" + field + "' does not exist");
                }
                columnIndexes.add(columnIndex);
            }

            int affectedRows = 0;
            String filename = table.getTableName() + ".tbl";
            int blockCount = fileManager.getBlockCount(filename);

            StatementContext statement = new StatementContext(wal, bufferPool, table::refreshFreeSpace);
            try {
                for (int blockNum = 0; blockNum < blockCount; blockNum++) {
                    Block block = new Block(filename, blockNum);
                    Page page = bufferPool.pinBlock(block);

                    try {
                        SlottedRecordPage recordPage = new SlottedRecordPage(page, schema, block, bufferPool, statement);
                        List<RecordWithSlot> records = recordPage.getAllRecords();

                        for (RecordWithSlot recordWithSlot : records) {
                            Object[] currentValues = recordWithSlot.getRecord();
                            Record currentRecord = new Record(currentValues);

                            if (!matchesPredicate(schema, currentRecord, updateData.getPredicate())) {
                                continue;
                            }

                            Object[] updatedValues = Arrays.copyOf(currentValues, currentValues.length);
                            for (int i = 0; i < columnIndexes.size(); i++) {
                                int columnIndex = columnIndexes.get(i);
                                DataType targetType = schema.getColumn(columnIndex).getType();
                                updatedValues[columnIndex] = convertValueToSchemaType(values.get(i), targetType);
                            }

                            if (!recordPage.update(recordWithSlot.getSlot(), updatedValues)) {
                                abort(statement, table);
                                return TableDto.forError(
                                    "Unable to update record at block " + blockNum + ", slot " + recordWithSlot.getSlot()
                                );
                            }
                            affectedRows++;
                        }
                    } finally {
                        bufferPool.unpinBlock(block);
                    }
                }

                // Before the commit: a unique index the new values break fails the statement (D-010 gap closed by D-020).
                table.rebuildIndexes();
                statement.commit();
            } catch (Exception e) {
                abort(statement, table);
                throw e;
            }
            emitMutationResultEvent(tableName, MutationOperation.UPDATE, affectedRows);
            return TableDto.forUpdateResult(affectedRows);
        } catch (Exception e) {
            e.printStackTrace();
            return TableDto.forError("Error updating records: " + e.getMessage());
        }
    }

    /**
     * Deletes records that satisfy the command predicate.
     *
     * @param deleteData parsed DELETE command data
     * @return update result table or an error table
     */
    private TableDto executeDelete(DeleteData deleteData) {
        String tableName = deleteData.getTableName();
        if (!tables.containsKey(tableName)) {
            return TableDto.forError("Table '" + tableName + "' does not exist");
        }

        Table table = tables.get(tableName);
        Schema schema = table.getSchema();
        DBPredicate predicate = null;
        if (deleteData.getPredicate() != null && !deleteData.getPredicate().isEmpty()) {
            predicate = deleteData.getPredicate().get(0);
        }

        try {
            int affectedRows = 0;
            String filename = table.getTableName() + ".tbl";
            int blockCount = fileManager.getBlockCount(filename);

            StatementContext statement = new StatementContext(wal, bufferPool, table::refreshFreeSpace);
            try {
                for (int blockNum = 0; blockNum < blockCount; blockNum++) {
                    Block block = new Block(filename, blockNum);
                    Page page = bufferPool.pinBlock(block);

                    try {
                        SlottedRecordPage recordPage = new SlottedRecordPage(page, schema, block, bufferPool, statement);
                        List<RecordWithSlot> records = recordPage.getAllRecords();

                        for (RecordWithSlot recordWithSlot : records) {
                            Record currentRecord = new Record(recordWithSlot.getRecord());
                            if (!matchesPredicate(schema, currentRecord, predicate)) {
                                continue;
                            }

                            if (recordPage.delete(recordWithSlot.getSlot())) {
                                affectedRows++;
                            }
                        }
                    } finally {
                        bufferPool.unpinBlock(block);
                    }
                }

                table.rebuildIndexes();
                statement.commit();
            } catch (Exception e) {
                abort(statement, table);
                throw e;
            }
            emitMutationResultEvent(tableName, MutationOperation.DELETE, affectedRows);
            return TableDto.forUpdateResult(affectedRows);
        } catch (Exception e) {
            e.printStackTrace();
            return TableDto.forError("Error deleting records: " + e.getMessage());
        }
    }

    /**
     * Converts a parsed constant into the expected storage type defined by schema.
     *
     * @param constant parsed constant value
     * @param targetType target schema type
     * @return converted Java value compatible with the target type
     */
    private Object convertValueToSchemaType(DBConstant constant, DataType targetType) {
        if (constant == null) {
            return null;
        }

        Object rawValue = constant.asJavaVal();
        if (rawValue == null) {
            return null;
        }

        switch (targetType) {
            case INTEGER:
                return convertToInteger(rawValue);
            
            case VARCHAR:
                return normalizeSqlLiteralString(rawValue.toString());
            
            default:
                throw new IllegalArgumentException("Unsupported target type: " + targetType);
        }
    }

    private Integer convertToInteger(Object rawValue) {
        if (rawValue instanceof Integer) {
            return (Integer) rawValue;
        }

        if (rawValue instanceof Number) {
            return ((Number) rawValue).intValue();
        }

        String normalized = normalizeSqlLiteralString(rawValue.toString());
        if (normalized.isEmpty()) {
            throw new IllegalArgumentException("Invalid integer value: empty input");
        }

        try {
            return Integer.parseInt(normalized);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Invalid integer value: " + rawValue);
        }
    }

    private String normalizeSqlLiteralString(String value) {
        String trimmed = value == null ? "" : value.trim();
        if (trimmed.length() >= 2 && trimmed.startsWith("'") && trimmed.endsWith("'")) {
            String inner = trimmed.substring(1, trimmed.length() - 1);
            return inner.replace("''", "'");
        }
        return trimmed;
    }

    @Override
    public void close() {
        // Closed in reverse order, also when the flush fails: the lock goes last, once no file is open.
        try (Closeable heldLock = lock; Closeable log = wal; Closeable tableFiles = fileManager::close) {
            bufferPool.flushAll();
        } catch (IOException e) {
            throw new RuntimeException("Failed to close query engine resources", e);
        }
    }
}
