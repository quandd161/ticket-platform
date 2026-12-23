package com.ticketing.remote;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** DB của ba service gộp lại phải giống hệt DB của monolith, trừ các khoá ngoại nối hai service. */
class ServiceSchemaTests {

    @Test
    void serviceSchemasAddUpToTheMonolithSchema() throws Exception {
        try (var postgres = new PostgreSQLContainer("postgres:18-alpine")) {
            postgres.start();
            Set<String> monolith = schema(postgres, "monolith", "db/migration", "db/core", "db/inventory");
            Set<String> services = new HashSet<>();
            for (var part : List.of(schema(postgres, "core", "db/baseline/core", "db/core"),
                    schema(postgres, "inventory", "db/baseline/inventory", "db/inventory"), schema(postgres, "queue", "db/baseline/queue"))) {
                assertThat(part).as("mỗi bảng thuộc đúng một service").noneMatch(services::contains);
                services.addAll(part);
            }
            monolith.remove("waiting_room constraint waiting_room_performance_id_fkey FOREIGN KEY (performance_id) REFERENCES performance(id)");
            assertThat(services).containsExactlyInAnyOrderElementsOf(monolith);
        }
    }

    private static Set<String> schema(PostgreSQLContainer postgres, String db, String... locations) throws Exception {
        postgres.execInContainer("createdb", "-U", postgres.getUsername(), db);
        var ds = new DriverManagerDataSource(postgres.getJdbcUrl().replaceAll("/[^/?]+(\\?|$)", "/" + db + "$1"),
                postgres.getUsername(), postgres.getPassword());
        Flyway.configure().dataSource(ds).locations(List.of(locations).stream().map(l -> "classpath:" + l).toArray(String[]::new))
                .load().migrate();
        return new HashSet<>(JdbcClient.create(ds).sql("""
                SELECT table_name || '.' || column_name || ' ' || data_type || ' null=' || is_nullable || ' ' || coalesce(column_default, '')
                FROM information_schema.columns WHERE table_schema = 'public' AND table_name <> 'flyway_schema_history'
                UNION ALL
                SELECT conrelid::regclass || ' constraint ' || conname || ' ' || pg_get_constraintdef(oid)
                FROM pg_constraint WHERE connamespace = 'public'::regnamespace AND contype <> 'n'
                      AND conrelid <> to_regclass('flyway_schema_history')
                UNION ALL
                SELECT indexdef FROM pg_indexes WHERE schemaname = 'public' AND tablename <> 'flyway_schema_history'""")
                .query(String.class).list());
    }
}
