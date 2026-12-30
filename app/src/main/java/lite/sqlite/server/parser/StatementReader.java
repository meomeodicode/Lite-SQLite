package lite.sqlite.server.parser;

import java.util.ArrayList;
import java.util.List;

import org.antlr.v4.runtime.CharStream;
import org.antlr.v4.runtime.ParserRuleContext;
import org.antlr.v4.runtime.misc.Interval;
import org.antlr.v4.runtime.tree.ParseTree;
import org.antlr.v4.runtime.tree.TerminalNode;
import org.apache.shardingsphere.sql.parser.autogen.MySQLStatementParser.*;

import lite.sqlite.server.model.SchemaPresentation;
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

/**
 * Turns a parse tree into a command. It is a whitelist: each node is read child by child, and a
 * child that is not asked for is refused. A clause this class has never heard of therefore fails
 * instead of being ignored.
 */
final class StatementReader {

    private final CharStream input;

    StatementReader(CharStream input) {
        this.input = input;
    }

    Object read(ExecuteContext execute) {
        ParseTree statement = execute.getChild(0);
        if (statement instanceof SelectContext select) {
            return select(select);
        }
        if (statement instanceof InsertContext insert) {
            return insert(insert);
        }
        if (statement instanceof UpdateContext update) {
            return update(update);
        }
        if (statement instanceof DeleteContext delete) {
            return delete(delete);
        }
        if (statement instanceof CreateTableContext createTable) {
            return createTable(createTable);
        }
        if (statement instanceof CreateIndexContext createIndex) {
            return createIndex(createIndex);
        }
        if (statement instanceof TerminalNode) {
            throw new IllegalArgumentException("Empty statement");
        }
        throw new IllegalArgumentException("Unsupported statement: " + text(statement));
    }

    private QueryData select(SelectContext select) {
        Node outer = new Node(select);
        Node expression = new Node(outer.take(QueryExpressionContext.class));
        outer.end();
        Node body = new Node(expression.take(QueryExpressionBodyContext.class));
        expression.end();
        Node primary = new Node(body.take(QueryPrimaryContext.class));
        body.end();
        Node specification = new Node(primary.take(QuerySpecificationContext.class));
        primary.end();

        specification.take("SELECT");
        Node projections = new Node(specification.take(ProjectionsContext.class));
        Node from = new Node(specification.take(FromClauseContext.class));
        DBPredicate predicate = where(specification.optional(WhereClauseContext.class));
        specification.end();

        from.take("FROM");
        String table = table(from.take(TableReferencesContext.class));
        from.end();

        List<String> fields = new ArrayList<>();
        boolean all = projections.optional(UnqualifiedShorthandContext.class) != null;
        if (!all) {
            do {
                fields.add(projection(projections.take(ProjectionContext.class)));
            } while (projections.optional(","));
        }
        projections.end();
        return new QueryData(fields, table, predicate, all);
    }

    private String projection(ProjectionContext projection) {
        String column = column(simple(only(projection, ExprContext.class)));
        if (column == null) {
            throw unsupported(projection);
        }
        return column;
    }

    private InsertData insert(InsertContext insert) {
        Node statement = new Node(insert);
        statement.take("INSERT");
        statement.take("INTO");
        String table = table(statement.take(TableNameContext.class));
        Node clause = new Node(statement.take(InsertValuesClauseContext.class));
        statement.end();

        clause.take("(");
        Node fields = new Node(clause.take(FieldsContext.class));
        clause.take(")");
        clause.take("VALUES");
        Node row = new Node(clause.take(AssignmentValuesContext.class));
        clause.end();

        List<String> columns = new ArrayList<>();
        do {
            InsertIdentifierContext identifier = fields.take(InsertIdentifierContext.class);
            String column = column(only(identifier, ColumnRefContext.class));
            if (column == null) {
                throw unsupported(identifier);
            }
            columns.add(column);
        } while (fields.optional(","));
        fields.end();

        List<DBConstant> values = new ArrayList<>();
        row.take("(");
        do {
            values.add(value(row.take(AssignmentValueContext.class)));
        } while (row.optional(","));
        row.take(")");
        row.end();

        if (columns.size() != values.size()) {
            throw new IllegalArgumentException("INSERT names " + columns.size() + " columns but gives "
                    + values.size() + " values");
        }
        return new InsertData(columns, values, table);
    }

    private UpdateData update(UpdateContext update) {
        Node statement = new Node(update);
        statement.take("UPDATE");
        String table = table(statement.take(TableReferencesContext.class));
        Node set = new Node(statement.take(SetAssignmentsClauseContext.class));
        DBPredicate predicate = where(statement.optional(WhereClauseContext.class));
        statement.end();

        List<String> columns = new ArrayList<>();
        List<DBConstant> values = new ArrayList<>();
        set.take("SET");
        do {
            Node assignment = new Node(set.take(AssignmentContext.class));
            ColumnRefContext reference = assignment.take(ColumnRefContext.class);
            assignment.take("=");
            DBConstant value = value(assignment.take(AssignmentValueContext.class));
            assignment.end();
            String column = column(reference);
            if (column == null) {
                throw unsupported(reference);
            }
            columns.add(column);
            values.add(value);
        } while (set.optional(","));
        set.end();
        return new UpdateData(columns, values, predicate, table);
    }

    private DeleteData delete(DeleteContext delete) {
        Node statement = new Node(delete);
        statement.take("DELETE");
        Node target = new Node(statement.take(SingleTableClauseContext.class));
        DBPredicate predicate = where(statement.optional(WhereClauseContext.class));
        statement.end();

        target.take("FROM");
        String table = table(target.take(TableNameContext.class));
        target.end();
        return new DeleteData(List.of(), List.of(predicate), table);
    }

    private CreateTableData createTable(CreateTableContext createTable) {
        Node statement = new Node(createTable);
        statement.take("CREATE");
        statement.take("TABLE");
        TableNameContext tableName = statement.take(TableNameContext.class);
        String table = table(tableName);
        // The name becomes a file name, so nothing else may get through, also not in backticks.
        if (!isPlainName(table)) {
            throw new IllegalArgumentException("Unsupported table name: " + text(tableName));
        }
        Node clause = new Node(statement.take(CreateDefinitionClauseContext.class));
        statement.end();

        clause.take("(");
        Node elements = new Node(clause.take(TableElementListContext.class));
        clause.take(")");
        clause.end();

        SchemaPresentation schema = new SchemaPresentation();
        do {
            Node element = new Node(elements.take(TableElementContext.class));
            Node column = new Node(element.take(ColumnDefinitionContext.class));
            element.end();
            IdentifierContext name = column.take(IdentifierContext.class);
            Node definition = new Node(column.take(FieldDefinitionContext.class));
            column.end();
            String columnName = unquote(name.getText());
            if (!isPlainName(columnName)) {
                throw new IllegalArgumentException("Unsupported column name: " + text(name));
            }
            if (schema.getFieldNames().stream().anyMatch(columnName::equalsIgnoreCase)) {
                throw new IllegalArgumentException("Duplicate column: " + columnName);
            }
            schema.addField(columnName, type(definition.take(DataTypeContext.class)));
            definition.end();
        } while (elements.optional(","));
        elements.end();
        return new CreateTableData(table, schema);
    }

    /** INT, INTEGER or VARCHAR(n), with nothing after it. */
    private String type(DataTypeContext dataType) {
        Node type = new Node(dataType);
        String name;
        if (type.optional("INT")) {
            name = "INT";
        } else if (type.optional("INTEGER")) {
            name = "INTEGER";
        } else if (type.optional("VARCHAR")) {
            Node length = new Node(type.take(FieldLengthContext.class));
            length.take("(");
            String digits = length.take(TerminalNode.class).getText();
            length.take(")");
            length.end();
            int n = integer(digits);
            // A row stores a string's length in one byte.
            if (n < 1 || n > 255) {
                throw new IllegalArgumentException("Unsupported column type: VARCHAR(" + n + ") (n from 1 to 255)");
            }
            name = "VARCHAR(" + n + ")";
        } else {
            throw new IllegalArgumentException("Unsupported column type: " + text(dataType));
        }
        type.end();
        return name;
    }

    private static boolean isPlainName(String name) {
        return name.matches("[A-Za-z_][A-Za-z0-9_]*");
    }

    private CreateIndexData createIndex(CreateIndexContext createIndex) {
        Node statement = new Node(createIndex);
        statement.take("CREATE");
        CreateIndexSpecificationContext kind = statement.optional(CreateIndexSpecificationContext.class);
        if (kind != null && !kind.getText().equalsIgnoreCase("UNIQUE")) {
            throw unsupported(kind);
        }
        statement.take("INDEX");
        IndexNameContext indexName = statement.take(IndexNameContext.class);
        statement.take("ON");
        String table = table(statement.take(TableNameContext.class));
        Node keys = new Node(statement.take(KeyListWithExpressionContext.class));
        statement.end();

        keys.take("(");
        KeyPartWithExpressionContext key = keys.take(KeyPartWithExpressionContext.class);
        keys.take(")"); // a second column fails here
        keys.end();

        IdentifierContext name = only(indexName, IdentifierContext.class);
        IdentifierContext column = only(only(only(key, KeyPartContext.class), ColumnNameContext.class),
                IdentifierContext.class);
        if (name == null || column == null) {
            throw unsupported(name == null ? indexName : key);
        }
        return new CreateIndexData(unquote(name.getText()), table, unquote(column.getText()), kind != null);
    }

    /** The one table of a FROM or UPDATE: no join, list, alias, hint or parentheses. */
    private String table(TableReferencesContext references) {
        TableNameContext name = only(only(only(references, TableReferenceContext.class), TableFactorContext.class),
                TableNameContext.class);
        if (name == null) {
            throw new IllegalArgumentException("Unsupported table reference: " + text(references)
                    + " (exactly one table, without alias or join)");
        }
        return table(name);
    }

    private String table(TableNameContext tableName) {
        NameContext name = only(tableName, NameContext.class);
        if (name == null) {
            throw new IllegalArgumentException("Unsupported qualified table name: " + text(tableName));
        }
        return unquote(name.getText());
    }

    /** An empty predicate (every row) only when there is no WHERE clause at all. */
    private DBPredicate where(WhereClauseContext where) {
        if (where == null) {
            return new DBPredicate();
        }
        Node clause = new Node(where);
        clause.take("WHERE");
        ExprContext expression = clause.take(ExprContext.class);
        clause.end();

        BooleanPrimaryContext comparison = only(expression, BooleanPrimaryContext.class);
        if (comparison != null && comparison.getChildCount() == 3
                && comparison.getChild(0) instanceof BooleanPrimaryContext left
                && comparison.getChild(1) instanceof ComparisonOperatorContext symbol
                && comparison.getChild(2) instanceof PredicateContext right) {
            String column = column(simple(only(left, PredicateContext.class)));
            ComparisonOperator operator = switch (symbol.getText()) {
                case "=" -> ComparisonOperator.EQUALS;
                case ">" -> ComparisonOperator.GREATER_THAN;
                case "<" -> ComparisonOperator.LESS_THAN;
                default -> null;
            };
            DBConstant value = literal(simple(right));
            if (column != null && operator != null && value != null) {
                return new DBPredicate(new DBTerm(column, operator, value));
            }
        }
        throw new IllegalArgumentException("Unsupported WHERE: " + text(expression)
                + " (only: column =, > or < a literal)");
    }

    private DBConstant value(AssignmentValueContext assignment) {
        DBConstant value = literal(simple(only(assignment, ExprContext.class)));
        if (value == null) {
            throw new IllegalArgumentException("Unsupported value: " + text(assignment)
                    + " (only an integer or a single-quoted string)");
        }
        return value;
    }

    /** An integer or a single-quoted string; null if the expression is something else. */
    private DBConstant literal(SimpleExprContext expression) {
        LiteralsContext literals = only(expression, LiteralsContext.class);
        NumberLiteralsContext number = only(literals, NumberLiteralsContext.class);
        if (number != null) {
            return new DBConstant(integer(number.getText()));
        }
        String_Context string = only(only(literals, StringLiteralsContext.class), String_Context.class);
        if (string == null || !string.getText().startsWith("'")) {
            return null;
        }
        return new DBConstant(decode(string.getText()));
    }

    /**
     * The string that a single-quoted literal stands for, by MySQL's rules. This is the only place
     * that reads quotes and backslashes; the lexer has already matched them up.
     */
    private static String decode(String literal) {
        StringBuilder decoded = new StringBuilder(literal.length());
        int closingQuote = literal.length() - 1;
        for (int i = 1; i < closingQuote; i++) {
            char c = literal.charAt(i);
            if (c == '\'') {
                i++; // the second quote of a doubled quote
            } else if (c == '\\') {
                c = literal.charAt(++i);
                switch (c) {
                    case '0' -> c = '\0';
                    case 'b' -> c = '\b';
                    case 'n' -> c = '\n';
                    case 'r' -> c = '\r';
                    case 't' -> c = '\t';
                    case 'Z' -> c = 0x1a;
                    case '%', '_' -> decoded.append('\\'); // MySQL keeps it, for LIKE
                    default -> { }
                }
            }
            decoded.append(c);
        }
        return decoded.toString();
    }

    private static int integer(String number) {
        if (!number.matches("[+-]?[0-9]+")) {
            throw new IllegalArgumentException("Unsupported number: " + number + " (integers only)");
        }
        try {
            return Integer.parseInt(number);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Number outside the INT range: " + number);
        }
    }

    private static SimpleExprContext simple(ExprContext expression) {
        return simple(only(only(expression, BooleanPrimaryContext.class), PredicateContext.class));
    }

    private static SimpleExprContext simple(PredicateContext predicate) {
        return only(only(predicate, BitExprContext.class), SimpleExprContext.class);
    }

    private static String column(SimpleExprContext expression) {
        return column(only(expression, ColumnRefContext.class));
    }

    /** An unqualified column name; null otherwise. */
    private static String column(ColumnRefContext reference) {
        IdentifierContext identifier = only(reference, IdentifierContext.class);
        return identifier == null ? null : unquote(identifier.getText());
    }

    /** The name without its backticks. Every identifier goes through here. */
    private static String unquote(String identifier) {
        boolean quoted = identifier.length() >= 2 && identifier.startsWith("`") && identifier.endsWith("`");
        return quoted ? identifier.substring(1, identifier.length() - 1) : identifier;
    }

    /** The child of {@code node} if it is the only one and of this type; null otherwise, also for a null node. */
    private static <T extends ParseTree> T only(ParseTree node, Class<T> type) {
        return node != null && node.getChildCount() == 1 && type.isInstance(node.getChild(0))
                ? type.cast(node.getChild(0)) : null;
    }

    /** The part of the statement as typed; getText() of a tree would drop the spaces. */
    private String text(ParseTree node) {
        if (node instanceof ParserRuleContext rule) {
            return input.getText(Interval.of(rule.getStart().getStartIndex(), rule.getStop().getStopIndex()));
        }
        return node.getText();
    }

    private IllegalArgumentException unsupported(ParseTree node) {
        return new IllegalArgumentException("Unsupported SQL: " + text(node));
    }

    /** Reads one node's children from left to right. */
    private final class Node {

        private final ParserRuleContext context;
        private final List<ParseTree> children = new ArrayList<>();
        private int next;

        Node(ParserRuleContext context) {
            this.context = context;
            for (int i = 0; i < context.getChildCount(); i++) {
                ParseTree child = context.getChild(i);
                // The grammar adds an empty node where an optional modifier such as IGNORE could stand.
                if (child instanceof TerminalNode || child.getChildCount() > 0) {
                    children.add(child);
                }
            }
        }

        <T extends ParseTree> T optional(Class<T> type) {
            if (next < children.size() && type.isInstance(children.get(next))) {
                return type.cast(children.get(next++));
            }
            return null;
        }

        <T extends ParseTree> T take(Class<T> type) {
            T child = optional(type);
            if (child == null) {
                throw unsupported(next < children.size() ? children.get(next) : context);
            }
            return child;
        }

        boolean optional(String token) {
            if (next < children.size() && children.get(next) instanceof TerminalNode terminal
                    && terminal.getText().equalsIgnoreCase(token)) {
                next++;
                return true;
            }
            return false;
        }

        void take(String token) {
            if (!optional(token)) {
                throw new IllegalArgumentException("Unsupported SQL: expected " + token + " at "
                        + text(next < children.size() ? children.get(next) : context));
            }
        }

        /** Refuses whatever is left, naming it from there to the end of this node. */
        void end() {
            if (next < children.size()) {
                ParseTree first = children.get(next);
                int start = first instanceof ParserRuleContext rule ? rule.getStart().getStartIndex()
                        : ((TerminalNode) first).getSymbol().getStartIndex();
                throw new IllegalArgumentException("Unsupported SQL: "
                        + input.getText(Interval.of(start, context.getStop().getStopIndex())));
            }
        }
    }
}
