package ch.so.agi.filegdb;

import java.io.*;
import java.net.URI;
import java.nio.file.*;

/** Preserves session identity across sibling resolution, normalization and directory traversal. */
record EditPath(EditFileSystem fs, Path delegate) implements Path {
  private Path wrap(Path p) {
    return p == null ? null : new EditPath(fs, p);
  }

  Path materialize() {
    try {
      return fs.provider().materialize(this);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  @Override
  public File toFile() {
    return materialize().toFile();
  }

  @Override
  public URI toUri() {
    return materialize().toUri();
  }

  @Override
  public String toString() {
    return delegate.toString();
  }

  @Override
  public EditFileSystem getFileSystem() {
    return fs;
  }

  @Override
  public boolean isAbsolute() {
    return delegate.isAbsolute();
  }

  @Override
  public Path getRoot() {
    return wrap(delegate.getRoot());
  }

  @Override
  public Path getFileName() {
    return wrap(delegate.getFileName());
  }

  @Override
  public Path getParent() {
    return wrap(delegate.getParent());
  }

  @Override
  public int getNameCount() {
    return delegate.getNameCount();
  }

  @Override
  public Path getName(int index) {
    return wrap(delegate.getName(index));
  }

  @Override
  public Path subpath(int begin, int end) {
    return wrap(delegate.subpath(begin, end));
  }

  @Override
  public boolean startsWith(Path p) {
    return p.getFileSystem() == fs && delegate.startsWith(fs.unwrap(p));
  }

  @Override
  public boolean endsWith(Path p) {
    return p.getFileSystem() == fs && delegate.endsWith(fs.unwrap(p));
  }

  @Override
  public Path normalize() {
    return wrap(delegate.normalize());
  }

  @Override
  public Path resolve(Path p) {
    return wrap(delegate.resolve(fs.unwrap(p)));
  }

  @Override
  public Path relativize(Path p) {
    return wrap(delegate.relativize(fs.unwrap(p)));
  }

  @Override
  public Path toAbsolutePath() {
    return wrap(delegate.toAbsolutePath());
  }

  @Override
  public Path toRealPath(LinkOption... options) throws IOException {
    fs.provider().checkAccess(this);
    return toAbsolutePath().normalize();
  }

  @Override
  public WatchKey register(
      WatchService watcher, WatchEvent.Kind<?>[] events, WatchEvent.Modifier... modifiers) {
    throw new UnsupportedOperationException();
  }

  @Override
  public int compareTo(Path p) {
    return delegate.compareTo(fs.unwrap(p));
  }
}
