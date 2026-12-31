package lite.sqlite.cli.engineview;

import java.util.function.IntConsumer;

import lite.sqlite.cli.TableDto;
import lite.sqlite.server.queryengine.QueryEngine;

/** The sample tables of {@code --demo}, which {@link lite.sqlite.cli.Lessons} uses. */
public final class DemoData {
    /** Enough rows for {@code orders} to fill several pages. */
    public static final int ORDERS = 1200;

    /** Enough rows for {@code books} to fill more pages than the buffer pool has frames. */
    static final int BOOKS = 900;

    private static final String[] NAMES = {"Alice", "Bob", "Chi", "Dara", "Emil", "Fay"};
    private static final int[] GRADES = {85, 92, 78, 96, 81, 89};
    private static final String[] ITEMS = {"Compass", "Lantern", "Mirror", "Rope", "Tent", "Stove", "Flask"};

    private DemoData() {
    }

    /** Fills an empty database; {@code progress} gets the percentage done. */
    public static void load(QueryEngine engine, int orders, IntConsumer progress) {
        check(engine.doUpdate("CREATE TABLE students (id INTEGER, name VARCHAR(50), grade INTEGER)"));
        for (int i = 0; i < NAMES.length; i++) {
            check(engine.doUpdate("INSERT INTO students (id, name, grade) VALUES (" + (i + 1) + ", '" + NAMES[i] + "', " + GRADES[i] + ")"));
        }
        check(engine.doUpdate("CREATE TABLE orders (id INTEGER, student_id INTEGER, item VARCHAR(30))"));
        for (int id = 1; id <= orders; id++) {
            String item = id == 88 || id == 307 || id == 613 ? "Atlas" : ITEMS[id % ITEMS.length];
            check(engine.doUpdate("INSERT INTO orders (id, student_id, item) VALUES (" + id + ", " + (id % 6 + 1) + ", '" + item + "')"));
            progress(id, orders + BOOKS, progress);
        }
        check(engine.doUpdate("CREATE TABLE books (id INTEGER, title VARCHAR(20), summary VARCHAR(255))"));
        String summary = "A long summary, so that few rows fit on a page. ".repeat(5);
        for (int id = 1; id <= BOOKS; id++) {
            check(engine.doUpdate("INSERT INTO books (id, title, summary) VALUES (" + id + ", 'Book " + id + "', '" + summary + "')"));
            progress(orders + id, orders + BOOKS, progress);
        }
        check(engine.doCreateIndex("CREATE INDEX idx_orders_id ON orders (id)"));
    }

    private static void progress(int done, int total, IntConsumer progress) {
        if (done * 100 / total != (done - 1) * 100 / total) {
            progress.accept(done * 100 / total);
        }
    }

    private static void check(TableDto result) {
        if (result.getErrorMessage() != null) {
            throw new IllegalStateException("Cannot load the sample data: " + result.getErrorMessage());
        }
    }
}
