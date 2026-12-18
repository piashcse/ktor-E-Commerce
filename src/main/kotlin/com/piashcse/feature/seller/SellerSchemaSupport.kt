package com.piashcse.feature.seller

import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import java.sql.Connection

/**
 * Feature-detect optional additive tables introduced by the seller-tools
 * hardening migration. Keeping the checks inside the active transaction lets
 * older database snapshots keep working while released deployments get
 * persistence and tamper-evidence as soon as the migration is applied.
 */
internal object SellerSchemaSupport {
    private val identifier = Regex("[a-z_][a-z0-9_]*")

    fun tableExists(name: String): Boolean {
        require(identifier.matches(name)) { "Invalid table name: $name" }
        val connection = TransactionManager.current().connection.connection as Connection
        connection.prepareStatement("SELECT to_regclass(?) IS NOT NULL").use { statement ->
            statement.setString(1, name)
            statement.executeQuery().use { result ->
                return result.next() && result.getBoolean(1)
            }
        }
    }
}
