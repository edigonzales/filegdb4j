package ch.so.agi.filegdb.jdbc;

import ch.so.agi.filegdb.catalog.Domain;
import ch.so.agi.filegdb.catalog.RelationshipClass;
import ch.so.agi.filegdb.write.RelationshipDefinition;
import java.sql.SQLException;
import java.util.List;

/** FileGDB-specific JDBC extension, obtained via Connection.unwrap(FileGdbCatalog.class). */
public interface FileGdbCatalog {
  /** Returns domain definitions in the current transaction. */
  List<Domain> domains() throws SQLException;

  /** Returns relationship classes in the current transaction. */
  List<RelationshipClass> relationships() throws SQLException;

  /** Adds a typed domain. Attach it to a new column with COMMENT 'DOMAIN:name'. */
  void createDomain(Domain domain) throws SQLException;

  /** Registers a simple relationship or a relationship over an existing link table. */
  void createRelationship(RelationshipDefinition definition) throws SQLException;
}
