package ch.so.agi.filegdb;

import java.nio.file.*;
import java.nio.file.attribute.UserPrincipalLookupService;
import java.util.*;

/** Session identity for the NIO paths used by the catalog, row writers and index builders. */
final class EditFileSystem extends FileSystem {
  private final EditOverlay overlay;
  private volatile boolean open = true;

  EditFileSystem(EditOverlay overlay) {
    this.overlay = overlay;
  }

  Path unwrap(Path path) {
    if (path instanceof EditPath edit && edit.getFileSystem() == this) return edit.delegate();
    throw new ProviderMismatchException();
  }

  @Override
  public EditOverlay provider() {
    return overlay;
  }

  @Override
  public void close() {
    open = false;
  }

  @Override
  public boolean isOpen() {
    return open;
  }

  @Override
  public boolean isReadOnly() {
    return false;
  }

  @Override
  public String getSeparator() {
    return FileSystems.getDefault().getSeparator();
  }

  @Override
  public Iterable<Path> getRootDirectories() {
    return List.of(overlay.root());
  }

  @Override
  public Iterable<FileStore> getFileStores() {
    return List.of();
  }

  @Override
  public Set<String> supportedFileAttributeViews() {
    return Set.of("basic");
  }

  @Override
  public Path getPath(String first, String... more) {
    return new EditPath(this, Path.of(first, more));
  }

  @Override
  public PathMatcher getPathMatcher(String pattern) {
    var matcher = FileSystems.getDefault().getPathMatcher(pattern);
    return p -> matcher.matches(unwrap(p));
  }

  @Override
  public UserPrincipalLookupService getUserPrincipalLookupService() {
    throw new UnsupportedOperationException();
  }

  @Override
  public WatchService newWatchService() {
    throw new UnsupportedOperationException();
  }
}
