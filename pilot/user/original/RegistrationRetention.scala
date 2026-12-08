package com.anjunar.stack.user

import com.anjunar.stack.user.security.FlowToken
import jakarta.persistence.{EntityManager, LockModeType}
import org.hibernate.Session
import org.hibernate.engine.spi.SessionFactoryImplementor
import org.hibernate.persister.collection.AbstractCollectionPersister

import java.sql.{Connection, DatabaseMetaData}
import java.time.LocalDateTime
import java.util
import scala.jdk.CollectionConverters.*
import scala.util.Using

/** Only the account and its registration data are eligible for automatic deletion. */
object RegistrationRetention {
  private val BatchSize = 100

  final case class Batch(next: Option[util.UUID], eligible: Int, protectedAccounts: Int)

  def process(cutoff: LocalDateTime, after: util.UUID, dryRun: Boolean)(
    cancelMail: Credential => Unit
  )(using em: EntityManager): Batch = {
    val ids = User.expiredRegistrationIds(cutoff, after, BatchSize)
    if (ids.isEmpty)
      return Batch(None, 0, 0)
    val references = foreignKeys()
    var eligible = 0
    var protectedAccounts = 0
    ids.foreach { id =>
      val user = em.find(
        classOf[User],
        id,
        if (dryRun)
          LockModeType.NONE
        else
          LockModeType.PESSIMISTIC_WRITE
      )
      if (user != null && isExpiredRegistration(user, cutoff)) {
        if (hasBusinessReferences(user, references))
          protectedAccounts += 1
        else {
          eligible += 1
          if (!dryRun) {
            cancelMail(UserAdministration.credentials(user).head)
            FlowToken.removeForUser(user)
            // The account only cascades to its own profile, emails and credentials. Profile data is excluded above.
            // Full account deletion delegates to feature participants that may delete business records.
            em.remove(user)
          }
        }
      }
    }
    Batch(Option.when(ids.size == BatchSize)(ids.last), eligible, protectedAccounts)
  }

  private def isExpiredRegistration(user: User, cutoff: LocalDateTime): Boolean = {
    val credentials = UserAdministration.credentials(user)
    user.created != null && !user.created.isAfter(cutoff) && !user.locked && user.image == null && user.info == null &&
    user.address == null && user.membershipRoles.isEmpty && user.emails.size() == 1 && credentials.length == 1 &&
    credentials.forall { credential =>
      (credential.isInstanceOf[PasswordCredential] || credential.isInstanceOf[WebAuthnCredential]) &&
      credential.roles.asScala.map(_.name).toSet == Set(UserAdministration.Guest)
    }
  }

  private final case class Reference(
    schema: String,
    table: String,
    column: String,
    targetColumn: String,
    deleteRule: Int
  ) {
    def exists(id: util.UUID, connection: Connection): Boolean = {
      // Only identifiers supplied by JDBC metadata reach this query. The account id is always bound.
      def quoted(name: String): String = "\"" + name.replace("\"", "\"\"") + "\""
      val relation = Option(schema).fold(quoted(table))(value => s"${quoted(value)}.${quoted(table)}")
      Using.resource(connection.prepareStatement(s"select 1 from $relation where ${quoted(column)} = ?")) { query =>
        query.setObject(1, id)
        query.setMaxRows(1)
        Using.resource(query.executeQuery())(_.next())
      }
    }
  }

  private val accountTable = "Core#User"
  private val emailTable = "Core#Email"
  private val credentialTable = "Core#Credential"

  private def foreignKeys()(using em: EntityManager): Map[String, Seq[Reference]] = {
    val session = em.unwrap(classOf[Session])
    val mappings = session.getSessionFactory.asInstanceOf[SessionFactoryImplementor].getMappingMetamodel
    val roles = mappings
      .getCollectionDescriptor(s"${classOf[Credential].getName}.roles")
      .asInstanceOf[AbstractCollectionPersister]
      .getTableName
      .split('.')
      .last
      .replace("\"", "")
    val owned = Map(
      accountTable -> Set((emailTable, "user_id")),
      emailTable -> Set((credentialTable, "email_id")),
      credentialTable -> Set(("Security#FlowToken", "credential_id"), (roles, "credential_id"))
    )
    session.doReturningWork { connection =>
      val tables =
        Using.resource(connection.getMetaData.getTables(null, connection.getSchema, "%", null)) { rows =>
          Iterator.continually(rows.next()).takeWhile(identity).map(_ => rows.getString("TABLE_NAME")).toVector
        }
      Seq(accountTable, emailTable, credentialTable)
        .map { name =>
          val table = tables
            .find(_.equalsIgnoreCase(name))
            .getOrElse(throw IllegalStateException(s"Registration retention cannot verify references to $name"))
          val refs =
            Using.resource(connection.getMetaData.getExportedKeys(null, connection.getSchema, table)) { rows =>
              Iterator
                .continually(rows.next())
                .takeWhile(identity)
                .map { _ =>
                  Reference(
                    rows.getString("FKTABLE_SCHEM"),
                    rows.getString("FKTABLE_NAME"),
                    rows.getString("FKCOLUMN_NAME"),
                    rows.getString("PKCOLUMN_NAME"),
                    rows.getInt("DELETE_RULE")
                  )
                }
                .filterNot { ref =>
                  ref.schema == connection.getSchema && ref.targetColumn.equalsIgnoreCase("id") &&
                  owned(name).exists((table, column) =>
                    table.equalsIgnoreCase(ref.table) && column.equalsIgnoreCase(ref.column)
                  )
                }
                .toVector
            }
          name -> refs
        }
        .toMap
    }
  }

  private def hasBusinessReferences(user: User, references: Map[String, Seq[Reference]])(using
    em: EntityManager
  ): Boolean = em
    .unwrap(classOf[Session])
    .doReturningWork { connection =>
      val email = user.emails.iterator().next()
      val credential = email.credentials.iterator().next()
      Seq(accountTable -> user.id, emailTable -> email.id, credentialTable -> credential.id).exists { (table, id) =>
        references(table).exists { ref =>
          // A restrictive FK also stops deletion if a new reference races with the checks.
          val restrictive =
            ref.deleteRule == DatabaseMetaData.importedKeyNoAction ||
              ref.deleteRule == DatabaseMetaData.importedKeyRestrict
          !restrictive || !ref.targetColumn.equalsIgnoreCase("id") || ref.exists(id, connection)
        }
      }
    }
}
