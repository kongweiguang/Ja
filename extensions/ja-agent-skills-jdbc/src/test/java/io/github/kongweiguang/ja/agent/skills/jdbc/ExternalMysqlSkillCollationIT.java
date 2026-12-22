/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.skills.jdbc;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.skills.SkillSourceException;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import javax.sql.DataSource;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * MySQL-only integration verification that {@link JdbcSkillSchema#install(DataSource)} rejects
 * pre-existing {@code ja_skill} tables using case-insensitive or {@code PAD SPACE} collations.
 *
 * <p>Separated from {@link ExternalJdbcSkillIT} so PostgreSQL CI runs can enforce
 * {@code skipped == 0} on dialect-neutral suites while {@code mysql-it} executes this check.
 *
 * @author kongweiguang
 */
class ExternalMysqlSkillCollationIT {
    private DataSource dataSource;

    /** Skips offline or non-MySQL runs and validates destructive reset opt-in. */
    @BeforeEach
    void prepareDatabase() throws SQLException {
        ExternalJdbcSkillSupport.OpenedDatabase opened =
                ExternalJdbcSkillSupport.openConfiguredDatabase();
        Assumptions.assumeTrue(opened.mysql(), "MySQL-specific collation verification");
        dataSource = opened.dataSource();
        ExternalJdbcSkillSupport.resetSkillSchema(dataSource);
    }

    /** Verifies MySQL installation fails fast if an existing {@code ja_skill} table uses a weak collation. */
    @Test
    void mysqlRejectsExistingCaseInsensitiveOrPadSpaceCollation() throws SQLException {
        try (Connection connection = dataSource.getConnection();
                Statement statement = connection.createStatement()) {
            statement.execute("""
                    CREATE TABLE ja_skill (
                        tenant_id VARCHAR(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL,
                        namespace VARCHAR(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL,
                        name VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
                        description VARCHAR(1024) NOT NULL,
                        body LONGTEXT NOT NULL,
                        disable_model_invocation BOOLEAN NOT NULL DEFAULT FALSE,
                        updated_at TIMESTAMP NOT NULL,
                        PRIMARY KEY (tenant_id, namespace, name)
                    ) ENGINE=InnoDB
                    """);
        }
        SkillSourceException error = assertThrows(
                SkillSourceException.class, () -> JdbcSkillSchema.install(dataSource));
        assertTrue(error.getMessage().contains("utf8mb4_0900_bin"));
    }
}
