package com.piashcse.database

import org.flywaydb.core.Flyway
import java.sql.DriverManager
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Applies the historical V1 schema and then upgrades the same scratch database
 * to the latest migration set, matching a production upgrade. Also verifies
 * V73's expression unique index landed as expected.
 */
class MigrationUpgradeIntegrationTest {
    @Test
    fun `database upgrades from baseline V1 to latest migrations`() {
        PostgresTestSupport.withDatabase { jdbcUrl, user, password ->
            val baseUrl = jdbcUrl.substringBefore('?')
            val dbName = "migration_upgrade_${UUID.randomUUID().toString().replace("-", "").take(12)}"
            val targetUrl = "${baseUrl.substringBeforeLast('/')}/$dbName"
            DriverManager.getConnection(jdbcUrl, user, password).use { connection ->
                connection.createStatement().use { statement ->
                    statement.execute("""CREATE DATABASE "$dbName"""")
                }
            }
            try {
                Flyway
                    .configure()
                    .dataSource(targetUrl, user, password)
                    .locations("classpath:db/migration")
                    .target("1")
                    .load()
                    .migrate()
                val baselineApplied =
                    Flyway
                        .configure()
                        .dataSource(targetUrl, user, password)
                        .locations("classpath:db/migration")
                        .load()
                        .info()
                        .applied()
                        .size
                assertTrue(baselineApplied >= 1, "expected V1 baseline to be applied")

                val latest =
                    Flyway
                        .configure()
                        .dataSource(targetUrl, user, password)
                        .locations("classpath:db/migration")
                        .baselineOnMigrate(true)
                        .validateOnMigrate(true)
                        .load()
                latest.migrate()
                val upgradedApplied = latest.info().applied().size
                assertTrue(upgradedApplied > baselineApplied, "expected upgrade to add migrations")

                DriverManager.getConnection(targetUrl, user, password).use { connection ->
                    connection.createStatement().use { statement ->
                        statement
                            .executeQuery(
                                "SELECT indexdef FROM pg_indexes " +
                                    "WHERE tablename = 'login_attempt' AND indexname = 'login_attempt_email_type_ip_idx'",
                            ).use { rows ->
                                assertTrue(rows.next(), "expected V73 login_attempt index to exist")
                                assertTrue(
                                    rows.getString(1).contains("COALESCE", ignoreCase = true),
                                    "expected V73 login_attempt index to coalesce nullable IP addresses",
                                )
                            }
                    }
                }
            } finally {
                DriverManager.getConnection(jdbcUrl, user, password).use { connection ->
                    connection.createStatement().use { statement ->
                        statement.execute("""DROP DATABASE IF EXISTS "$dbName" WITH (FORCE)""")
                    }
                }
            }
        }
    }
}
