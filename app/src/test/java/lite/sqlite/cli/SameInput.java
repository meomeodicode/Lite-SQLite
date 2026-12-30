package lite.sqlite.cli;

import java.util.List;

/** One script and the engine calls it must cause, the same in both shells (S5.1). */
public final class SameInput {

    public static final String SCRIPT = """
            -- it's a note; not a statement
              /* ; */ SELECT * FROM t WHERE v = 'a;b';
            # don't; split
            create   UNIQUE
              index i ON t (id);
            CREATE /* x; */ INDEX j ON t (v);
            UPDATE t SET v = 'it''s;\\';x' WHERE id = 2;
            INSERT INTO t (id, v) VALUES (1, "it's;");
            INSERT INTO `a;'b` (id) VALUES (1);
            INSERT INTO t (id, v) VALUES (3, 'C:\\new\\r
            -- not; a comment /* ');
            SELECT 1--1;
            ;
            -- trailing; comment
            """;

    public static final List<String> CALLS = List.of(
            "query:-- it's a note; not a statement\n  /* ; */ SELECT * FROM t WHERE v = 'a;b'",
            "index:# don't; split\ncreate   UNIQUE\n  index i ON t (id)",
            "index:CREATE /* x; */ INDEX j ON t (v)",
            "update:UPDATE t SET v = 'it''s;\\';x' WHERE id = 2",
            "update:INSERT INTO t (id, v) VALUES (1, \"it's;\")",
            "update:INSERT INTO `a;'b` (id) VALUES (1)",
            "update:INSERT INTO t (id, v) VALUES (3, 'C:\\new\\r\n-- not; a comment /* ')",
            "query:SELECT 1--1");

    private SameInput() {
    }
}
