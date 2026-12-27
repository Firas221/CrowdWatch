package crowdwatch.db;

import crowdwatch.ds.LinkedList;
import java.sql.*;
import java.time.LocalDateTime;

/** Runs SQL statements with their values, reads rows, and turns values into what a column holds. */
final class Sql {
    private Sql() {}

    /**
     * Inserts rows with one prepared statement, sent to the database in batches of 500.
     * The column types are taken from the statement's parameter metadata, so null values get the right SQL type.
     */
    private static int insert(Connection c, String sql, LinkedList<Object[]> rows) throws SQLException {
        int changed = 0;
        try (PreparedStatement p = c.prepareStatement(sql)) {
            ParameterMetaData md = p.getParameterMetaData();
            int n = 0;
            for (Object[] row : rows) {
                for (int k = 0; k < row.length; k++) {
                    Object v = row[k];
                    if (v == null) p.setNull(k + 1, md.getParameterType(k + 1));
                    else if (v instanceof Integer x) p.setInt(k + 1, x);
                    else if (v instanceof Long x) p.setLong(k + 1, x);
                    else if (v instanceof Timestamp t) p.setTimestamp(k + 1, t);
                    else p.setString(k + 1, (String) v);
                }
                p.addBatch();
                // values are bound as parameters; the statement names only fixed tables and columns
                if (++n % 500 == 0)
                    changed += count(
                            p
                                    .executeBatch()); // nosemgrep:
                                                      // java.lang.security.audit.formatted-sql-string.formatted-sql-string
            }
            changed += count(
                    p.executeBatch()); // nosemgrep: java.lang.security.audit.formatted-sql-string.formatted-sql-string
        }
        return changed;
    }

    private static int count(int[] results) {
        int n = 0;
        for (int r : results) if (r > 0) n += r;
        return n;
    }

    static LinkedList<Object[]> one(Object... values) {
        LinkedList<Object[]> rows = new LinkedList<>();
        rows.addLast(values);
        return rows;
    }

    /**
     * Runs a statement once for each row of values (once without values if rows is null) and
     * notes it in the journal entry being made, if any; with {@code ifChanged}, only when it
     * changed a row. @return the rows it changed
     */
    static int run(Connection c, String sql, LinkedList<Object[]> rows, StringBuilder rec, boolean ifChanged)
            throws SQLException {
        if (rows != null && rows.isEmpty()) return 0;
        int n;
        if (rows == null)
            try (Statement st = c.createStatement()) {
                n = st.executeUpdate(sql);
            }
        else n = insert(c, sql, rows);
        if (rec != null && (!ifChanged || n > 0)) Journal.statement(rec, sql, rows);
        return n;
    }

    /** @return the text cut to at most {@code max} characters (null stays null) */
    static String fit(String s, int max) {
        return s == null || s.length() <= max ? s : s.substring(0, max);
    }

    /** What to do with one row of a query. */
    interface Row {
        void read(ResultSet rs) throws SQLException;
    }

    /** Runs a query and hands each row, in order, to {@code row}. */
    static void eachRow(Connection c, String sql, Row row) throws SQLException {
        try (Statement s = c.createStatement();
                ResultSet rs = s.executeQuery(sql)) {
            while (rs.next()) row.read(rs);
        }
    }

    // column names of a table in table order, read once
    private static final java.util.concurrent.ConcurrentHashMap<String, String[]> COLUMNS =
            new java.util.concurrent.ConcurrentHashMap<>();

    static String[] columns(Connection c, String table) throws SQLException {
        String[] cols = COLUMNS.get(table);
        if (cols != null) return cols;
        LinkedList<String> names = new LinkedList<>();
        try (Statement st = c.createStatement();
                // the table name is one of TABLES, never input
                // nosemgrep: java.lang.security.audit.formatted-sql-string.formatted-sql-string
                ResultSet rs = st.executeQuery("SELECT * FROM " + table + " WHERE 1 = 0")) {
            ResultSetMetaData md = rs.getMetaData();
            for (int k = 1; k <= md.getColumnCount(); k++) names.addLast(md.getColumnName(k));
        }
        cols = names.toArray(new String[0]);
        COLUMNS.put(table, cols);
        return cols;
    }

    // LocalDateTime -> SQL timestamp, keeping null
    static Timestamp ts(LocalDateTime d) {
        return d == null ? null : Timestamp.valueOf(d);
    }

    // SQL timestamp -> LocalDateTime, keeping null
    static LocalDateTime dt(Timestamp t) {
        return t == null ? null : t.toLocalDateTime();
    }
}
