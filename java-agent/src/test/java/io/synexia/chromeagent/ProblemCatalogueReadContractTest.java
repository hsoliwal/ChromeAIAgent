// SPDX-License-Identifier: Apache-2.0
package io.synexia.chromeagent;

import java.io.IOException;
import java.lang.reflect.Proxy;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.channels.NonWritableChannelException;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessMode;
import java.nio.file.CopyOption;
import java.nio.file.DirectoryStream;
import java.nio.file.FileStore;
import java.nio.file.FileSystem;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.nio.file.StandardOpenOption;
import java.nio.file.WatchService;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.FileAttributeView;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.UserPrincipalLookupService;
import java.nio.file.spi.FileSystemProvider;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** A deterministic local provider exposes growth after size admission and records actual reads. */
final class ProblemCatalogueReadContractTest {
    private static final int LIMIT = 2_097_152;
    private static final String HEADER = "source\tid\tcategory\ttitle\ttags\turl\n";
    private static final byte[] GOOD = (HEADER
            + "leetcode\titem\tsearch\tItem\tarray\thttps://leetcode.com/problems/item/\n")
            .getBytes(StandardCharsets.UTF_8);
    private static int checks;
    private ProblemCatalogueReadContractTest() { }

    static int verify() throws IOException {
        checks = 0;
        interruptedDefaultFile();
        GrowingFile within = new GrowingFile(GOOD, 0, GOOD.length);
        List<ProblemReference> result = ProblemCatalogueTsv.load(within.path);
        check(result.size() == 1 && result.get(0).id().equals("item"), "within-limit growth retained");
        check(within.bytesRead == GOOD.length, "read exact accepted contents");
        closed(within);

        GrowingFile lateWithin = new GrowingFile(GOOD, HEADER.length(), GOOD.length);
        lateWithin.growOnRead = true;
        check(ProblemCatalogueTsv.load(lateWithin.path).size() == 1,
                "growth after channel size query retains complete row");
        check(lateWithin.bytesRead == GOOD.length, "read beyond stale channel size");
        closed(lateWithin);

        GrowingFile lateOverflow = new GrowingFile(GOOD, HEADER.length(), LIMIT + 4096);
        lateOverflow.growOnRead = true;
        refused(lateOverflow, "catalogue capacity exceeded");
        check(lateOverflow.bytesRead == LIMIT + 1L, "late growth uses one-byte capacity probe");
        closed(lateOverflow);

        byte[] exactBytes = exactLimitCatalogue();
        GrowingFile exact = new GrowingFile(exactBytes, LIMIT, LIMIT);
        check(ProblemCatalogueTsv.load(exact.path).size() == 2048, "exact 2 MiB catalogue accepted");
        check(exact.bytesRead == LIMIT, "exact-limit content retained");
        closed(exact);

        for (int actual : new int[] {LIMIT + 1, LIMIT + 4096, 64 * 1024 * 1024}) {
            GrowingFile overflow = new GrowingFile(GOOD, GOOD.length, actual);
            refused(overflow, "catalogue capacity exceeded");
            check(overflow.bytesRead <= LIMIT + 1L, "growth read beyond one-byte capacity probe");
            closed(overflow);
        }

        GrowingFile alreadyLarge = new GrowingFile(GOOD, LIMIT + 1, LIMIT + 1);
        alreadyLarge.forbidOpen = true;
        refused(alreadyLarge, "catalogue requires an existing approved absolute regular file <=2 MiB");
        check(alreadyLarge.opens == 0 && alreadyLarge.bytesRead == 0,
                "known oversize refused before content open");

        GrowingFile readFailure = new GrowingFile(GOOD, GOOD.length, GOOD.length);
        readFailure.readFailure = new IOException("controlled read failure");
        check(failure(readFailure) == readFailure.readFailure, "preserve read failure identity");
        closed(readFailure);

        GrowingFile closeFailure = new GrowingFile(GOOD, GOOD.length, LIMIT + 1);
        closeFailure.closeFailure = new IOException("controlled close failure");
        check(failure(closeFailure) == closeFailure.closeFailure,
                "close failure precedes caller capacity validation");
        closed(closeFailure);

        GrowingFile both = new GrowingFile(GOOD, GOOD.length, GOOD.length);
        both.readFailure = new IOException("primary read failure");
        both.closeFailure = new IOException("suppressed close failure");
        IOException combined = failure(both);
        check(combined == both.readFailure, "read failure remains primary");
        check(combined.getSuppressed().length == 1 && combined.getSuppressed()[0] == both.closeFailure,
                "preserve suppressed close failure");
        closed(both);
        return checks;
    }

    private static void interruptedDefaultFile() throws IOException {
        Path path = Files.createTempFile("catalogue-interrupt-", ".tsv");
        boolean wasInterrupted = Thread.currentThread().isInterrupted();
        try {
            Files.write(path, GOOD);
            Thread.currentThread().interrupt();
            check(ProblemCatalogueTsv.load(path).size() == 1,
                    "default-provider read retains interrupted-thread acceptance");
            check(Thread.currentThread().isInterrupted(), "caller interrupt flag retained");
        } finally {
            if (!wasInterrupted) Thread.interrupted();
            Files.delete(path);
        }
    }

    private static void refused(GrowingFile file, String message) {
        check(message.equals(failure(file).getMessage()), "preserve catalogue admission diagnostic");
    }

    private static IOException failure(GrowingFile file) {
        try { ProblemCatalogueTsv.load(file.path); }
        catch (IOException expected) { return expected; }
        throw new AssertionError("invalid catalogue read accepted");
    }

    private static void closed(GrowingFile file) {
        check(file.opens == 1 && file.closed, "owned content channel closed");
    }

    private static void check(boolean condition, String description) {
        if (!condition) throw new AssertionError(description);
        checks++;
    }

    /** Valid ASCII records make the byte limit exact without relying on malformed padding. */
    private static byte[] exactLimitCatalogue() {
        StringBuilder document = new StringBuilder(LIMIT).append(HEADER);
        int row = 0;
        while (document.length() < LIMIT) {
            int length = Math.min(1024, LIMIT - document.length());
            String id = String.format(Locale.ROOT, "row-%04d", row++);
            String prefix = "leetcode\t" + id + "\tsearch\tX\t";
            String suffix = "\thttps://leetcode.com/problems/" + id + "/\n";
            int tagBytes = length - prefix.length() - suffix.length();
            int tagCount = (tagBytes + 65) / 65;
            if (tagBytes < 1 || tagCount > 16) throw new AssertionError("invalid exact-limit fixture");
            int remaining = tagBytes - tagCount + 1;
            document.append(prefix);
            for (int tag = 0; tag < tagCount; tag++) {
                if (tag != 0) document.append(',');
                int size = Math.min(64, remaining - (tagCount - tag - 1));
                document.append((char) ('a' + tag)).append("x".repeat(size - 1));
                remaining -= size;
            }
            document.append(suffix);
        }
        if (document.length() != LIMIT || row != 2048) throw new AssertionError("fixture byte/row count");
        return document.toString().getBytes(StandardCharsets.UTF_8);
    }

    /** Generated tail bytes avoid allocating the declared grown file inside the test fixture. */
    private static final class GrowingFile extends FileSystemProvider {
        private final byte[] contents;
        private final int initialSize;
        private final int grownSize;
        private int opens;
        private boolean closed;
        private boolean forbidOpen;
        private boolean growOnRead;
        private long bytesRead;
        private IOException readFailure;
        private IOException closeFailure;
        private final FileSystem system = new FileSystem() {
            @Override public FileSystemProvider provider() { return GrowingFile.this; }
            @Override public void close() { }
            @Override public boolean isOpen() { return true; }
            @Override public boolean isReadOnly() { return true; }
            @Override public String getSeparator() { return "/"; }
            @Override public Iterable<Path> getRootDirectories() { return List.of(path); }
            @Override public Iterable<FileStore> getFileStores() { return List.of(); }
            @Override public Set<String> supportedFileAttributeViews() { return Set.of("basic"); }
            @Override public Path getPath(String first, String... more) { return path; }
            @Override public PathMatcher getPathMatcher(String pattern) { throw unused(); }
            @Override public UserPrincipalLookupService getUserPrincipalLookupService() { throw unused(); }
            @Override public WatchService newWatchService() { throw unused(); }
        };
        private final Path path = (Path) Proxy.newProxyInstance(Path.class.getClassLoader(),
                new Class<?>[] {Path.class}, (proxy, method, arguments) -> switch (method.getName()) {
                    case "getFileSystem" -> system;
                    case "isAbsolute" -> true;
                    case "toString" -> "/fixture/catalogue.tsv";
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == arguments[0];
                    default -> throw unused();
                });

        private GrowingFile(byte[] contents, int initialSize, int grownSize) {
            this.contents = contents;
            this.initialSize = initialSize;
            this.grownSize = grownSize;
        }
        private static UnsupportedOperationException unused() {
            return new UnsupportedOperationException("fixture supports only read admission");
        }
        @Override public String getScheme() { return "growing"; }
        @Override public FileSystem newFileSystem(URI uri, Map<String, ?> environment) { return system; }
        @Override public FileSystem getFileSystem(URI uri) { return system; }
        @Override public Path getPath(URI uri) { return path; }
        @Override public SeekableByteChannel newByteChannel(Path ignored, Set<? extends OpenOption> options,
                FileAttribute<?>... attributes) {
            if (forbidOpen) throw new AssertionError("oversize file opened before admission");
            for (OpenOption option : options) {
                if (option != StandardOpenOption.READ) throw new AssertionError("changed read-open option");
            }
            opens++;
            return new SeekableByteChannel() {
                private int position;
                private boolean open = true;
                @Override public int read(ByteBuffer destination) throws IOException {
                    if (readFailure != null) throw readFailure;
                    if (position == grownSize) return -1;
                    int count = Math.min(destination.remaining(), grownSize - position);
                    for (int i = 0; i < count; i++) {
                        destination.put(position < contents.length ? contents[position] : (byte) 'x');
                        position++;
                    }
                    bytesRead += count;
                    return count;
                }
                @Override public int write(ByteBuffer source) { throw new NonWritableChannelException(); }
                @Override public long position() { return position; }
                @Override public SeekableByteChannel position(long value) {
                    position = Math.toIntExact(value); return this;
                }
                @Override public long size() {
                    return growOnRead && bytesRead == 0 ? initialSize : grownSize;
                }
                @Override public SeekableByteChannel truncate(long size) { throw new NonWritableChannelException(); }
                @Override public boolean isOpen() { return open; }
                @Override public void close() throws IOException {
                    if (!open) return;
                    open = false;
                    closed = true;
                    if (closeFailure != null) throw closeFailure;
                }
            };
        }
        @Override public <A extends BasicFileAttributes> A readAttributes(Path ignored, Class<A> type,
                LinkOption... options) {
            return type.cast(new BasicFileAttributes() {
                @Override public FileTime lastModifiedTime() { return FileTime.fromMillis(0); }
                @Override public FileTime lastAccessTime() { return FileTime.fromMillis(0); }
                @Override public FileTime creationTime() { return FileTime.fromMillis(0); }
                @Override public boolean isRegularFile() { return true; }
                @Override public boolean isDirectory() { return false; }
                @Override public boolean isSymbolicLink() { return false; }
                @Override public boolean isOther() { return false; }
                @Override public long size() { return opens == 0 ? initialSize : grownSize; }
                @Override public Object fileKey() { return GrowingFile.this; }
            });
        }
        @Override public void checkAccess(Path ignored, AccessMode... modes) { }
        @Override public <V extends FileAttributeView> V getFileAttributeView(Path ignored, Class<V> type,
                LinkOption... options) { return null; }
        @Override public Map<String, Object> readAttributes(Path ignored, String names,
                LinkOption... options) { throw unused(); }
        @Override public void setAttribute(Path ignored, String name, Object value,
                LinkOption... options) { throw unused(); }
        @Override public DirectoryStream<Path> newDirectoryStream(Path ignored,
                DirectoryStream.Filter<? super Path> filter) { throw unused(); }
        @Override public void createDirectory(Path ignored, FileAttribute<?>... attributes) { throw unused(); }
        @Override public void delete(Path ignored) { throw unused(); }
        @Override public void copy(Path source, Path target, CopyOption... options) { throw unused(); }
        @Override public void move(Path source, Path target, CopyOption... options) { throw unused(); }
        @Override public boolean isSameFile(Path first, Path second) { return first == second; }
        @Override public boolean isHidden(Path ignored) { return false; }
        @Override public FileStore getFileStore(Path ignored) { throw unused(); }
    }
}
