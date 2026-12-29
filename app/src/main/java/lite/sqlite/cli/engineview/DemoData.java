package lite.sqlite.cli.engineview;

import java.util.List;
import java.util.function.IntConsumer;

import lite.sqlite.cli.TableDto;
import lite.sqlite.server.queryengine.QueryEngine;

/** Sample tables and statements that show a scan, an index lookup and a write next to each other. */
public final class DemoData {
    /** Enough rows for {@code orders} to fill several pages. */
    public static final int ORDERS = 1200;

    static final List<String> STATEMENTS = List.of(
            "SELECT * FROM students;",
            "SELECT * FROM orders WHERE item = 'Atlas';",
            "SELECT * FROM orders WHERE id = 542;",
            "INSERT INTO students (id, name, grade) VALUES (7, 'Grace', 91);",
            "UPDATE students SET grade = 95 WHERE id = 2;",
            "SELECT * FROM studnets;");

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
            if (id * 100 / orders != (id - 1) * 100 / orders) {
                progress.accept(id * 100 / orders);
            }
        }
        check(engine.doCreateIndex("CREATE INDEX idx_orders_id ON orders (id)"));
    }

    private static void check(TableDto result) {
        if (result.getErrorMessage() != null) {
            throw new IllegalStateException("Cannot load the sample data: " + result.getErrorMessage());
        }
    }
}
