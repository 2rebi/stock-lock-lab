package lab.fifo;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.UUID;

import org.springframework.test.context.DynamicPropertyRegistry;

class PostgresTestSchema {
    private final String schema = "fifo_test_" + UUID.randomUUID().toString().replace("-", "");

    void configureDatabase(DynamicPropertyRegistry properties) throws Exception {
        execute("CREATE SCHEMA " + schema);
        properties.add("purchase.queue.name", () -> schema);
        properties.add("purchase.queue.expires-ms", () -> 600_000);
        properties.add("spring.datasource.hikari.schema", () -> schema);
    }

    void remove() throws Exception {
        execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
    }

    private static void execute(String sql) throws Exception {
        String port = System.getenv().getOrDefault("FIFO_DB_PORT", "55439");
        String url = System.getenv().getOrDefault("SPRING_DATASOURCE_URL",
                "jdbc:postgresql://127.0.0.1:" + port + "/stock_fifo");
        String user = System.getenv().getOrDefault("SPRING_DATASOURCE_USERNAME", "stock_fifo");
        String password = System.getenv().getOrDefault("SPRING_DATASOURCE_PASSWORD", "stock_fifo");
        try (Connection connection = DriverManager.getConnection(url, user, password);
                Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }
}
