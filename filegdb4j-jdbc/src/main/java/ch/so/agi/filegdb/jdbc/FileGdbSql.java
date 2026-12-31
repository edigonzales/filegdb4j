package ch.so.agi.filegdb.jdbc;

import java.sql.SQLFeatureNotSupportedException;
import java.util.Locale;

/**
 * The JDBC subset needs a write decision before H2 opens the first cursor. H2 2.3 treats a query on
 * a data change delta table as read-only. Keep the original SQL for H2 and classify only unquoted
 * tokens here.
 */
record FileGdbSql(String sql, boolean writes, boolean changesSchema) {
  static FileGdbSql parse(String input) throws SQLFeatureNotSupportedException {
    var tokens = new StringBuilder();
    int end = input.length();
    for (int i = 0; i < input.length(); ) {
      char c = input.charAt(i);
      if (Character.isWhitespace(c)) {
        i++;
      } else if (input.startsWith("--", i) || input.startsWith("//", i)) {
        while (i < input.length() && "\r\n".indexOf(input.charAt(i)) < 0) i++;
      } else if (input.startsWith("/*", i)) {
        int depth = 1;
        i += 2;
        while (depth > 0) {
          if (i >= input.length()) throw new SQLFeatureNotSupportedException("Open SQL comment");
          if (input.startsWith("/*", i)) {
            depth++;
            i += 2;
          } else if (input.startsWith("*/", i)) {
            depth--;
            i += 2;
          } else i++;
        }
      } else if (end != input.length()) {
        throw new SQLFeatureNotSupportedException("Multiple commands");
      } else if (c == ';') {
        end = i++;
      } else if (input.startsWith("$$", i)) {
        int close = input.indexOf("$$", i + 2);
        if (close < 0) throw new SQLFeatureNotSupportedException("Open SQL string");
        i = close + 2;
        tokens.append("? ");
      } else if (c == 39 || c == '"' || c == 96) {
        i++;
        while (i < input.length()) {
          if (input.charAt(i++) != c) continue;
          if (i == input.length() || input.charAt(i) != c) break;
          i++;
        }
        tokens.append("? ");
      } else if (Character.isJavaIdentifierPart(c)) {
        int start = i++;
        while (i < input.length() && Character.isJavaIdentifierPart(input.charAt(i))) i++;
        tokens.append(input.substring(start, i).toUpperCase(Locale.ROOT)).append(' ');
      } else {
        tokens.append(c).append(' ');
        i++;
      }
    }
    String statement = input.substring(0, end).strip();
    String words = tokens.toString();
    if (words.startsWith("CREATE TABLE "))
      return new FileGdbSql(
          statement + "\n ENGINE \"" + FileGdbEngine.class.getName() + "\"", true, true);
    if (words.startsWith("DROP TABLE ") || words.startsWith("CREATE INDEX "))
      return new FileGdbSql(statement, true, true);
    boolean write =
        switch (words.substring(0, Math.max(0, words.indexOf(' ')))) {
          case "INSERT", "UPDATE", "DELETE" -> true;
          case "SELECT", "WITH" -> deltaTable(words);
          case "EXPLAIN" ->
              words.startsWith("EXPLAIN ANALYZE ")
                  && (deltaTable(words)
                      || words.matches("EXPLAIN ANALYZE (INSERT|UPDATE|DELETE|MERGE) .*"));
          default -> throw new SQLFeatureNotSupportedException("Unsupported FileGDB statement");
        };
    return new FileGdbSql(statement, write, false);
  }

  private static boolean deltaTable(String words) {
    return words.contains(" FINAL TABLE ( ")
        || words.contains(" OLD TABLE ( ")
        || words.contains(" NEW TABLE ( ");
  }
}
