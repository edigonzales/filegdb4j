package ch.so.agi.filegdb;

import static java.nio.file.StandardOpenOption.*;

import java.io.IOException;
import java.net.URI;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.nio.file.attribute.*;
import java.nio.file.spi.FileSystemProvider;
import java.util.*;

/**
 * One provider per edit, never registered globally. Only files in inherited may be read from the
 * original, and only through a read-only channel. All other names resolve in work. Removing a name
 * from inherited therefore also records a deletion if work lacks the file.
 */
final class EditOverlay extends FileSystemProvider {
  private final Path source, work;
  private final DirectorySnapshot snapshot;
  private final Set<Path> inherited;
  private final Runnable cancellation;
  private final EditFileSystem fs = new EditFileSystem(this);
  private boolean sealed;

  EditOverlay(Path source, Path work, Runnable cancellation) throws IOException {
    this(source, work, cancellation, IntegrityMode.MANAGED, false);
  }

  EditOverlay(Path source, Path work, Runnable cancellation, IntegrityMode mode, boolean create)
      throws IOException {
    this.source = source;
    this.work = work;
    this.cancellation = cancellation;
    snapshot =
        create
            ? new DirectorySnapshot(source, cancellation)
            : DirectorySnapshot.capture(source, work, cancellation, mode);
    inherited = snapshot.files();
  }

  Path root() {
    return new EditPath(fs, work);
  }

  synchronized void close() {
    fs.close();
  }

  /** Freeze the routing table. An unchanged edit can skip publication entirely. */
  synchronized boolean seal() throws IOException {
    ensureOpen();
    close();
    sealed = true;
    if (!snapshot.matchesWork(work, inherited)) return true;
    snapshot.verifyOriginal();
    return false;
  }

  void complete() throws IOException {
    complete(Files::createLink);
  }

  @FunctionalInterface
  interface Linker {
    void link(Path link, Path existing) throws IOException;
  }

  /** No open view can write a link. Complete the candidate before starting the swap journal. */
  synchronized void complete(Linker linker) throws IOException {
    if (!sealed) throw new IllegalStateException("Edit is not sealed");
    for (Path relative : inherited) {
      cancellation.run();
      Path dest = work.resolve(relative);
      Path existing = source.resolve(relative);
      try {
        linker.link(dest, existing);
      } catch (IOException | UnsupportedOperationException unavailable) {
        try {
          snapshot.copyVerified(relative, dest);
          FileGdbEditSession.force(dest);
        } catch (IOException failure) {
          failure.addSuppressed(unavailable);
          throw failure;
        }
      }
    }
    snapshot.verifyOriginal();
  }

  private void ensureOpen() {
    if (!fs.isOpen()) throw new ClosedFileSystemException();
  }

  private Path relative(Path path) throws IOException {
    ensureOpen();
    Path absolute = fs.unwrap(path).toAbsolutePath().normalize();
    if (!absolute.startsWith(work)) throw new AccessDeniedException(path.toString());
    Path name = work.relativize(absolute);
    Path current = work;
    for (Path part : name) {
      current = current.resolve(part);
      if (Files.isSymbolicLink(current))
        throw new IOException("Symbolic link in workspace: " + current);
    }
    return name;
  }

  private Path read(Path name) {
    return (inherited.contains(name) ? source : work).resolve(name);
  }

  private void privatize(Path name) throws IOException {
    if (!inherited.contains(name)) return;
    snapshot.copyVerified(name, work.resolve(name));
    inherited.remove(name);
  }

  synchronized Path materialize(Path path) throws IOException {
    Path name = relative(path);
    for (Path file : List.copyOf(inherited)) privatize(file);
    return work.resolve(name);
  }

  @Override
  public synchronized FileChannel newFileChannel(
      Path path, Set<? extends OpenOption> options, FileAttribute<?>... attrs) throws IOException {
    Path name = relative(path);
    if (!inherited.contains(name)) return FileChannel.open(work.resolve(name), options, attrs);
    if (options.contains(DELETE_ON_CLOSE))
      throw new UnsupportedOperationException("DELETE_ON_CLOSE");
    if (!options.contains(WRITE) && !options.contains(APPEND)) {
      // Never forward arbitrary open options to an original.
      if (!Set.of(READ, LinkOption.NOFOLLOW_LINKS).containsAll(options))
        throw new UnsupportedOperationException("Unsupported read options: " + options);
      return FileChannel.open(source.resolve(name), READ, LinkOption.NOFOLLOW_LINKS);
    }
    if (options.contains(CREATE_NEW)) throw new FileAlreadyExistsException(path.toString());
    if (options.contains(TRUNCATE_EXISTING)) {
      snapshot.remember(name);
      var create = new HashSet<OpenOption>(options);
      create.add(CREATE_NEW);
      var result = FileChannel.open(work.resolve(name), create, attrs);
      inherited.remove(name);
      return result;
    }
    privatize(name);
    return FileChannel.open(work.resolve(name), options, attrs);
  }

  @Override
  public FileChannel newByteChannel(
      Path path, Set<? extends OpenOption> options, FileAttribute<?>... attrs) throws IOException {
    return newFileChannel(path, options, attrs);
  }

  @Override
  public synchronized DirectoryStream<Path> newDirectoryStream(
      Path path, DirectoryStream.Filter<? super Path> filter) throws IOException {
    Path name = relative(path);
    var children = new LinkedHashSet<Path>();
    try (var stream = Files.newDirectoryStream(work.resolve(name))) {
      for (var child : stream) children.add(path.resolve(child.getFileName().toString()));
    }
    for (Path file : inherited) {
      if (Objects.equals(file.getParent(), name.toString().isEmpty() ? null : name))
        children.add(path.resolve(file.getFileName().toString()));
    }
    var result = new ArrayList<Path>();
    for (Path child : children) if (filter.accept(child)) result.add(child);
    return new DirectoryStream<>() {
      private boolean used;

      public Iterator<Path> iterator() {
        if (used) throw new IllegalStateException();
        used = true;
        return Collections.unmodifiableList(result).iterator();
      }

      public void close() {
        used = true;
      }
    };
  }

  @Override
  public synchronized void delete(Path path) throws IOException {
    Path name = relative(path);
    if (name.toString().isEmpty()) throw new AccessDeniedException(path.toString());
    if (inherited.contains(name)) {
      snapshot.remember(name);
      inherited.remove(name);
      return;
    }
    if (inherited.stream().anyMatch(p -> p.startsWith(name)))
      throw new DirectoryNotEmptyException(path.toString());
    Files.delete(work.resolve(name));
  }

  @Override
  public synchronized void createDirectory(Path path, FileAttribute<?>... attrs)
      throws IOException {
    Path name = relative(path);
    if (inherited.contains(name)) throw new FileAlreadyExistsException(path.toString());
    Files.createDirectory(work.resolve(name), attrs);
  }

  @Override
  public synchronized void move(Path from, Path to, CopyOption... options) throws IOException {
    Path src = relative(from), dest = relative(to);
    if (!Files.isRegularFile(read(src), LinkOption.NOFOLLOW_LINKS))
      throw new IOException("Only component files may be moved: " + from);
    if (src.equals(dest)) return;
    if (inherited.contains(dest)
        && !Arrays.asList(options).contains(StandardCopyOption.REPLACE_EXISTING))
      throw new FileAlreadyExistsException(to.toString());
    if (inherited.contains(dest)) snapshot.remember(dest);
    privatize(src);
    Files.move(work.resolve(src), work.resolve(dest), options);
    inherited.remove(dest);
  }

  @Override
  public synchronized void copy(Path from, Path to, CopyOption... options) throws IOException {
    Path src = relative(from), dest = relative(to);
    if (src.equals(dest)) return;
    if (inherited.contains(dest)
        && !Arrays.asList(options).contains(StandardCopyOption.REPLACE_EXISTING))
      throw new FileAlreadyExistsException(to.toString());
    if (inherited.contains(dest)) snapshot.remember(dest);
    Files.copy(read(src), work.resolve(dest), options);
    inherited.remove(dest);
  }

  @Override
  public synchronized void checkAccess(Path path, AccessMode... modes) throws IOException {
    Path actual = read(relative(path));
    actual.getFileSystem().provider().checkAccess(actual, modes);
  }

  @Override
  public synchronized <A extends BasicFileAttributes> A readAttributes(
      Path path, Class<A> type, LinkOption... options) throws IOException {
    return Files.readAttributes(read(relative(path)), type, LinkOption.NOFOLLOW_LINKS);
  }

  @Override
  public synchronized Map<String, Object> readAttributes(
      Path path, String attributes, LinkOption... options) throws IOException {
    return Files.readAttributes(read(relative(path)), attributes, LinkOption.NOFOLLOW_LINKS);
  }

  @Override
  public synchronized boolean isSameFile(Path a, Path b) throws IOException {
    return b.getFileSystem() == fs && Files.isSameFile(read(relative(a)), read(relative(b)));
  }

  @Override
  public synchronized boolean isHidden(Path path) throws IOException {
    return Files.isHidden(read(relative(path)));
  }

  @Override
  public synchronized FileStore getFileStore(Path path) throws IOException {
    relative(path);
    return Files.getFileStore(work);
  }

  // Native attribute views can mutate their underlying files, so never expose them.
  @Override
  public <V extends FileAttributeView> V getFileAttributeView(
      Path path, Class<V> type, LinkOption... options) {
    return null;
  }

  @Override
  public void setAttribute(Path path, String attr, Object value, LinkOption... options) {
    throw new UnsupportedOperationException();
  }

  @Override
  public String getScheme() {
    return "filegdb-edit";
  }

  @Override
  public FileSystem newFileSystem(URI uri, Map<String, ?> env) {
    throw new UnsupportedOperationException();
  }

  @Override
  public FileSystem getFileSystem(URI uri) {
    throw new FileSystemNotFoundException();
  }

  @Override
  public Path getPath(URI uri) {
    throw new UnsupportedOperationException();
  }
}
