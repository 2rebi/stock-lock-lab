package lab.stock;

import java.util.List;
import java.util.Locale;

import org.springframework.jdbc.core.JdbcTemplate;

// 각 DB가 보고하는 잠금 대기를 같은 형식의 세션 ID와 SQL로 읽는다.
enum LabDatabase {
    H2("SESSION_ID()", """
            SELECT session_id, blocker_id, executing_statement
            FROM information_schema.sessions
            WHERE session_state = 'BLOCKED' AND LOCATE(?, LOWER(executing_statement)) > 0
            """),
    POSTGRESQL("pg_backend_pid()", """
            SELECT pid, UNNEST(pg_blocking_pids(pid)), query
            FROM pg_stat_activity
            WHERE datname = current_database() AND wait_event_type = 'Lock' AND STRPOS(query, ?) > 0
            """),
    MYSQL("CONNECTION_ID()", """
            SELECT waiter.processlist_id, blocker.processlist_id, waiter.processlist_info
            FROM performance_schema.data_lock_waits waits
            JOIN performance_schema.threads waiter ON waiter.thread_id = waits.requesting_thread_id
            JOIN performance_schema.threads blocker ON blocker.thread_id = waits.blocking_thread_id
            WHERE LOCATE(?, waiter.processlist_info) > 0
            """);

    static final LabDatabase SELECTED = valueOf(
            System.getProperty("stock.db", System.getenv().getOrDefault("LAB_DB", "h2")).toUpperCase(Locale.ROOT));
    final String sessionIdFunction;
    private final String waitsSql;

    LabDatabase(String sessionIdFunction, String waitsSql) {
        this.sessionIdFunction = sessionIdFunction;
        this.waitsSql = waitsSql;
    }

    List<LockWait> lockWaits(JdbcTemplate jdbc, String table) {
        return jdbc.query(waitsSql, (row, index) ->
                new LockWait(row.getLong(1), row.getLong(2), row.getString(3)), table);
    }

    record LockWait(long waiter, long blocker, String sql) {}
}
