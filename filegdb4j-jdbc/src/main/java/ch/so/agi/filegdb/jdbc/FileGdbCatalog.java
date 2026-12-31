package ch.so.agi.filegdb.jdbc;

import ch.so.agi.filegdb.catalog.Domain;
import ch.so.agi.filegdb.catalog.RelationshipClass;
import ch.so.agi.filegdb.write.RelationshipDefinition;
import java.sql.SQLException;
import java.util.List;

/** FileGDB-specific JDBC extension, obtained via Connection.unwrap(FileGdbCatalog.class). */
public interface FileGdbCatalog {
  /**
   * @return domain definitions visible in the current transaction
   * @throws SQLException if the session is unavailable or the catalog cannot be read
   */
  List<Domain> domains() throws SQLException;

  /**
   * @return relationship classes visible in the current transaction
   * @throws SQLException if the session is unavailable or the catalog cannot be read
   */
  List<RelationshipClass> relationships() throws SQLException;

  /**
   * Adds a typed domain. Attach it to a new column with COMMENT 'DOMAIN:name'.
   *
   * @param domain definition to register
   * @throws SQLException on conflicts, read-only access or storage failures
   */
  void createDomain(Domain domain) throws SQLException;

  /**
   * Registers a simple relationship or a relationship over an existing link table.
   *
   * @param definition relationship and key fields to register
   * @throws SQLException on invalid definitions, read-only access or storage failures
   */
  void createRelationship(RelationshipDefinition definition) throws SQLException;
}
