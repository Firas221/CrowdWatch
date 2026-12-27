package crowdwatch.db;

import crowdwatch.ds.LinkedList;
import java.sql.*;

/**
 * One table of the current state and how it differs from what the database holds. Rows are
 * found by their first {@code keys} columns.
 */
final class Table {
    /** A column that may name a person and is stored encrypted: its place in the row and its width. */
    record Personal(int at, int width) {}

    final String name;
    final LinkedList<Object[]> rows;
    final int keys;
    final Personal[] personal;
    final java.util.HashMap<String, Long> now = new java.util.HashMap<>();
    final LinkedList<Object[]> inserts = new LinkedList<>(), updates = new LinkedList<>();
    final LinkedList<String> deletes = new LinkedList<>();

    Table(String name, LinkedList<Object[]> rows, int keys, Personal[] personal) {
        this.name = name;
        this.rows = rows;
        this.keys = keys;
        this.personal = personal;
    }

    void compare(java.util.HashMap<String, Long> before) {
        for (Object[] r : rows) {
            String k = key(r, keys);
            long fp = fingerprint(r);
            now.put(k, fp);
            Long was = before == null ? null : before.get(k);
            if (was == null) inserts.addLast(r);
            else if (was != fp) updates.addLast(r);
        }
        if (before != null) for (String k : before.keySet()) if (!now.containsKey(k)) deletes.addLast(k);
    }

    LinkedList<Object[]> changed() {
        LinkedList<Object[]> all = new LinkedList<>();
        for (Object[] r : inserts) all.addLast(r);
        for (Object[] r : updates) all.addLast(r);
        return all;
    }

    int delete(Connection c, boolean cleared, StringBuilder rec) throws SQLException {
        if (cleared) return 0;
        if (deletes.isEmpty()) return 0;
        String[] cols = Sql.columns(c, name);
        StringBuilder sql = new StringBuilder("DELETE FROM " + name + " WHERE ");
        for (int k = 0; k < keys; k++)
            sql.append(k > 0 ? " AND " : "").append(cols[k]).append(" = ?");
        LinkedList<Object[]> rows = new LinkedList<>();
        try (PreparedStatement p = c.prepareStatement(sql.toString())) {
            ParameterMetaData md = p.getParameterMetaData();
            for (String key : deletes) {
                String[] parts = key.split("\u0001", -1);
                Object[] r = new Object[keys];
                for (int k = 0; k < keys; k++) {
                    int type = md.getParameterType(k + 1);
                    r[k] = type == Types.INTEGER || type == Types.BIGINT
                            ? (Object) Integer.parseInt(parts[k])
                            : parts[k];
                }
                rows.addLast(r);
            }
        }
        Sql.run(c, sql.toString(), rows, rec, false);
        return deletes.size();
    }

    int write(Connection c, StringBuilder rec) throws SQLException {
        String[] cols = Sql.columns(c, name);
        if (!updates.isEmpty()) {
            StringBuilder sql = new StringBuilder("UPDATE " + name + " SET ");
            for (int k = keys; k < cols.length; k++)
                sql.append(k > keys ? ", " : "").append(cols[k]).append(" = ?");
            sql.append(" WHERE ");
            for (int k = 0; k < keys; k++)
                sql.append(k > 0 ? " AND " : "").append(cols[k]).append(" = ?");
            LinkedList<Object[]> shifted = new LinkedList<>();
            for (Object[] r : updates) {
                Object[] x = new Object[r.length];
                System.arraycopy(r, keys, x, 0, r.length - keys);
                System.arraycopy(r, 0, x, r.length - keys, keys);
                shifted.addLast(x);
            }
            Sql.run(c, sql.toString(), shifted, rec, false);
        }
        if (!inserts.isEmpty()) {
            StringBuilder sql = new StringBuilder("INSERT INTO " + name + " VALUES (");
            for (int k = 0; k < cols.length; k++) sql.append(k > 0 ? ",?" : "?");
            Sql.run(c, sql.append(')').toString(), inserts, rec, false);
        }
        return updates.size() + inserts.size();
    }

    private static String key(Object[] r, int keys) {
        StringBuilder sb = new StringBuilder();
        for (int k = 0; k < keys; k++) sb.append(k > 0 ? "\u0001" : "").append(r[k]);
        return sb.toString();
    }

    // 64-bit FNV-1a over the row's values, with a separator between them
    private static long fingerprint(Object[] r) {
        long h = 0xcbf29ce484222325L;
        for (Object v : r) {
            String t = v == null ? "\u0000" : v.toString();
            for (int k = 0; k < t.length(); k++) {
                h ^= t.charAt(k);
                h *= 0x100000001b3L;
            }
            h ^= 0x1f;
            h *= 0x100000001b3L;
        }
        return h;
    }
}
