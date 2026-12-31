package ch.so.agi.filegdb;

/**
 * How an edit checks the original before publication. Both modes require exclusive writer access.
 */
public enum IntegrityMode {
  /** Check all component metadata and hash the files being copied, replaced or removed. */
  MANAGED,
  /** Additionally hash every original file at open and again before committing. */
  STRICT
}
