package multiundo;

import ij.ImageStack;

import java.awt.image.ColorModel;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.Buffer;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.util.Set;

/**
 * Undo pixels moved out of memory: one raw file per stack, in a folder of this
 * Fiji session under a per-user folder in the system's temporary folder. The folder
 * is deleted when Fiji quits; folders of sessions that crashed are deleted at the
 * next start (their lock file is no longer held).
 * <p>
 * The temporary folder may be shared by all users of the machine (/tmp on Linux):
 * the per-user folder is created readable by its owner only, is used only if it is
 * a real folder owned by this user, and symbolic links are never followed when
 * cleaning up.
 */
final class DiskStore {

	/** Pixels of one stack on disk. */
	static final class Stored {
		final File file;
		final int width, height, size, bitDepth;
		final String[] labels;
		final ColorModel cm;
		final long length;

		Stored(File file, int width, int height, int size, int bitDepth, String[] labels, ColorModel cm, long length) {
			this.file = file;
			this.width = width;
			this.height = height;
			this.size = size;
			this.bitDepth = bitDepth;
			this.labels = labels;
			this.cm = cm;
			this.length = length;
		}
	}

	private static final int CHUNK = 1 << 20;

	private static File session;
	private static RandomAccessFile lockFile;
	private static FileLock lock;
	private static long used;
	private static int counter;

	private DiskStore() { }

	/** This session's folder, or null if nothing was written yet. */
	static synchronized File currentSession() {
		return session;
	}

	static File root() {
		return new File(System.getProperty("java.io.tmpdir"), "MultiUndo-" + userName());
	}

	/** The folder name of version 1.0.0, shared by all users; only cleaned if it is this user's. */
	private static File legacyRoot() {
		return new File(System.getProperty("java.io.tmpdir"), "MultiUndo");
	}

	private static String userName() {
		String u = System.getProperty("user.name", "");
		u = u.replaceAll("[^A-Za-z0-9._-]", "_");
		return u.isEmpty() ? "user" : u;
	}

	private static boolean posix(Path p) {
		return p.getFileSystem().supportedFileAttributeViews().contains("posix");
	}

	private static final Set<PosixFilePermission> OWNER_ONLY = PosixFilePermissions.fromString("rwx------");

	/**
	 * Creates {@code dir} if needed (owner-only on POSIX systems) and checks that it is a real
	 * folder (not a symbolic link) owned by this user, with no access for others.
	 */
	private static void ensurePrivateDir(File dir) throws IOException {
		Path p = dir.toPath();
		boolean posix = posix(p);
		try {
			if (posix) Files.createDirectory(p, PosixFilePermissions.asFileAttribute(OWNER_ONLY));
			else Files.createDirectory(p);
		} catch (FileAlreadyExistsException ignored) {
			// checked below
		}
		checkPrivateDir(p);
		if (posix) Files.setPosixFilePermissions(p, OWNER_ONLY);
	}

	/** Throws unless {@code p} is a real folder (not a link) that belongs to this user. */
	private static void checkPrivateDir(Path p) throws IOException {
		if (Files.isSymbolicLink(p) || !Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS))
			throw new IOException(p + " is not a folder");
		if (posix(p) && !Files.getOwner(p, LinkOption.NOFOLLOW_LINKS).equals(me()))
			throw new IOException(p + " belongs to another user");
	}

	private static UserPrincipal me;

	/** The owner of files this process creates (compared as a principal, not by name). */
	private static synchronized UserPrincipal me() throws IOException {
		if (me == null) {
			Path probe = Files.createTempFile("multiundo", ".own");
			try {
				me = Files.getOwner(probe, LinkOption.NOFOLLOW_LINKS);
			} finally {
				Files.deleteIfExists(probe);
			}
		}
		return me;
	}

	/** True if {@code p} is a real folder (not a link) that belongs to this user. */
	private static boolean isPrivateDir(Path p) {
		try {
			checkPrivateDir(p);
			return true;
		} catch (IOException e) {
			return false;
		}
	}

	/** Bytes of all files of this session. */
	static synchronized long used() {
		return used;
	}

	/** Free space on the disk of the folder (bytes), or -1 if unknown. */
	static long usable() {
		File r = root();
		File f = r.exists() ? r : r.getParentFile();
		return f == null ? -1 : f.getUsableSpace();
	}

	private static synchronized File sessionDir() throws IOException {
		if (session != null) return session;
		File root = root();
		ensurePrivateDir(root);
		cleanStale(root);
		Path rp = root.toPath();
		FileAttribute<?>[] attrs = posix(rp)
			? new FileAttribute<?>[] { PosixFilePermissions.asFileAttribute(OWNER_ONLY) } : new FileAttribute<?>[0];
		File dir = Files.createTempDirectory(rp, "session-", attrs).toFile();
		lockFile = new RandomAccessFile(new File(dir, ".lock"), "rw");
		lock = lockFile.getChannel().tryLock();
		session = dir;
		final File d = dir;
		Runtime.getRuntime().addShutdownHook(new Thread(() -> {
			try {
				if (lock != null) lock.release();
				lockFile.close();
			} catch (IOException ignored) {
				// deleted anyway
			}
			deleteTree(d);
		}, "Multi-Undo disk cleanup"));
		return dir;
	}

	private static void deleteLater(File f) {
		try {
			f.deleteOnExit();
		} catch (IllegalStateException e) {
			// shutting down: left for the next start
		}
	}

	/** At start: removes what crashed sessions left (in the background; can be gigabytes). */
	static void cleanStaleLater() {
		Thread t = new Thread(() -> {
			try {
				synchronized (DiskStore.class) {
					for (File root : new File[] { root(), legacyRoot() }) {
						if (!isPrivateDir(root.toPath())) continue; // missing, a link, or another user's
						if (root.equals(legacyRoot()) && posix(root.toPath())) { // 1.0.0 folder writable by others: leave it
							Set<PosixFilePermission> pm = Files.getPosixFilePermissions(root.toPath(), LinkOption.NOFOLLOW_LINKS);
							if (pm.contains(PosixFilePermission.GROUP_WRITE) || pm.contains(PosixFilePermission.OTHERS_WRITE)) continue;
						}
						cleanStale(root);
						if (root.equals(legacyRoot())) root.delete(); // only succeeds if empty
					}
				}
			} catch (Throwable ignored) {
				// tried again when this session first writes
			}
		}, "Multi-Undo disk cleanup at start");
		t.setDaemon(true);
		t.start();
	}

	/** Test hook: creates the per-user folder if needed and runs the start-up cleanup now. */
	static synchronized File cleanStaleForTest() throws IOException {
		File r = root();
		ensurePrivateDir(r);
		cleanStale(r);
		return r;
	}

	/** Deletes the folders of sessions that ended without cleaning up (Fiji crashed or was killed). */
	private static void cleanStale(File root) {
		File[] dirs = root.listFiles();
		if (dirs == null) return;
		for (File d : dirs) {
			if (!d.getName().startsWith("session-") || d.equals(session)) continue;
			if (!isPrivateDir(d.toPath())) continue; // never follow a link, never touch another user's folder
			File l = new File(d, ".lock");
			boolean free = false;
			if (!l.exists()) free = System.currentTimeMillis() - d.lastModified() > 60_000; // not one that is just starting
			else try (RandomAccessFile raf = new RandomAccessFile(l, "rw")) {
				FileLock fl = raf.getChannel().tryLock();
				if (fl != null) {
					free = true;
					fl.release();
				}
			} catch (Exception e) {
				free = false; // held by a running Fiji (or not ours to judge)
			}
			if (free) deleteTree(d);
		}
	}

	/** Deletes {@code f} and, if it is a real folder, its contents; symbolic links are removed, never followed. */
	private static void deleteTree(File f) {
		Path p = f.toPath();
		if (!Files.isSymbolicLink(p) && Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) {
			File[] c = f.listFiles();
			if (c != null) for (File x : c) deleteTree(x);
		}
		if (!f.delete()) try {
			f.deleteOnExit();
		} catch (IllegalStateException e) {
			// already shutting down: left for the next start
		}
	}

	/** Writes the stack's pixels; the stack itself is not changed. */
	static Stored write(ImageStack stack) throws IOException {
		File dir = sessionDir();
		File f;
		synchronized (DiskStore.class) {
			f = new File(dir, "s" + (++counter) + ".raw");
		}
		int n = stack.getSize();
		String[] labels = new String[n];
		int bitDepth = stack.getBitDepth();
		ByteBuffer buf = ByteBuffer.allocateDirect(CHUNK).order(ByteOrder.nativeOrder());
		long length = 0;
		try (RandomAccessFile raf = new RandomAccessFile(f, "rw"); FileChannel ch = raf.getChannel()) {
			for (int i = 1; i <= n; i++) {
				labels[i - 1] = stack.getSliceLabel(i);
				length += writeArray(ch, buf, stack.getPixels(i));
			}
		} catch (IOException | RuntimeException e) {
			if (!f.delete()) deleteLater(f);
			throw e;
		}
		synchronized (DiskStore.class) {
			used += length;
		}
		return new Stored(f, stack.getWidth(), stack.getHeight(), n, bitDepth, labels, stack.getColorModel(), length);
	}

	private static long writeArray(FileChannel ch, ByteBuffer buf, Object a) throws IOException {
		int len, unit;
		if (a instanceof byte[]) { len = ((byte[]) a).length; unit = 1; }
		else if (a instanceof short[]) { len = ((short[]) a).length; unit = 2; }
		else if (a instanceof float[]) { len = ((float[]) a).length; unit = 4; }
		else if (a instanceof int[]) { len = ((int[]) a).length; unit = 4; }
		else throw new IOException("unsupported pixels " + (a == null ? "null" : a.getClass().getName()));
		int per = CHUNK / unit;
		for (int off = 0; off < len; off += per) {
			int k = Math.min(per, len - off);
			((Buffer) buf).clear();
			if (unit == 1) buf.put((byte[]) a, off, k);
			else if (a instanceof short[]) buf.asShortBuffer().put((short[]) a, off, k);
			else if (a instanceof float[]) buf.asFloatBuffer().put((float[]) a, off, k);
			else buf.asIntBuffer().put((int[]) a, off, k);
			((Buffer) buf).position(0);
			((Buffer) buf).limit(k * unit);
			while (buf.hasRemaining()) ch.write(buf);
		}
		return (long) len * unit;
	}

	/** Reads the pixels back into a new stack. */
	static ImageStack read(Stored s) throws IOException {
		ImageStack stack = new ImageStack(s.width, s.height, s.cm);
		int len = s.width * s.height;
		ByteBuffer buf = ByteBuffer.allocateDirect(CHUNK).order(ByteOrder.nativeOrder());
		try (RandomAccessFile raf = new RandomAccessFile(s.file, "r"); FileChannel ch = raf.getChannel()) {
			for (int i = 0; i < s.size; i++) {
				Object a;
				switch (s.bitDepth) {
					case 8: a = new byte[len]; break;
					case 16: a = new short[len]; break;
					case 24: a = new int[len]; break;
					default: a = new float[len]; break;
				}
				readArray(ch, buf, a, len);
				stack.addSlice(s.labels[i], a);
			}
		}
		return stack;
	}

	private static void readArray(FileChannel ch, ByteBuffer buf, Object a, int len) throws IOException {
		int unit = a instanceof byte[] ? 1 : a instanceof short[] ? 2 : 4;
		int per = CHUNK / unit;
		for (int off = 0; off < len; off += per) {
			int k = Math.min(per, len - off);
			((Buffer) buf).clear();
			((Buffer) buf).limit(k * unit);
			while (buf.hasRemaining()) if (ch.read(buf) < 0) throw new IOException("undo file truncated");
			((Buffer) buf).position(0);
			if (unit == 1) buf.get((byte[]) a, off, k);
			else if (a instanceof short[]) buf.asShortBuffer().get((short[]) a, off, k);
			else if (a instanceof float[]) buf.asFloatBuffer().get((float[]) a, off, k);
			else buf.asIntBuffer().get((int[]) a, off, k);
		}
	}

	static void delete(Stored s) {
		if (s == null) return;
		if (s.file.delete() || !s.file.exists()) {
			synchronized (DiskStore.class) {
				used -= s.length;
			}
		} else {
			deleteLater(s.file);
		}
	}
}
