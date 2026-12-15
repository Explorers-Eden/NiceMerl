package eu.explorerseden.nicemerl;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Set;

/**
 * Writes a file so that it is never left half written: the text goes to a temp file next to it and
 * replaces the file in one step. A crash in the middle leaves the old file as it was.
 */
final class SafeFiles {
	private SafeFiles() {}

	static void write(Path file, String text) throws IOException {
		Path dir = file.toAbsolutePath().getParent();
		Files.createDirectories(dir);
		Path tmp = Files.createTempFile(dir, file.getFileName() + ".", ".tmp");
		try {
			// A temp file starts owner-only; keep what the old file allowed.
			try {
				Set<PosixFilePermission> perms = Files.exists(file) ? Files.getPosixFilePermissions(file) : PosixFilePermissions.fromString("rw-r--r--");
				Files.setPosixFilePermissions(tmp, perms);
			} catch (UnsupportedOperationException | IOException ignored) {
				// Not a POSIX file system: the folder's defaults apply.
			}
			try (FileChannel ch = FileChannel.open(tmp, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
				ByteBuffer buf = ByteBuffer.wrap(text.getBytes(StandardCharsets.UTF_8));
				while (buf.hasRemaining()) ch.write(buf);
				// Never make the game wait for the disk: a slow disk would stall it until the watchdog stops the server.
				if (!"Server thread".equals(Thread.currentThread().getName())) ch.force(true);
			}
			try {
				Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
			} catch (AtomicMoveNotSupportedException e) {
				Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
			}
		} finally {
			Files.deleteIfExists(tmp);
		}
	}
}
