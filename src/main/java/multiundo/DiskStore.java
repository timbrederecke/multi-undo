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

/**
 * Undo pixels moved out of memory: one raw file per stack, in a folder of this
 * Fiji session under the system's temporary folder. The folder is deleted when
 * Fiji quits; folders of sessions that crashed are deleted at the next start
 * (their lock file is no longer held).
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
		return new File(System.getProperty("java.io.tmpdir"), "MultiUndo");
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
		if (!root.isDirectory() && !root.mkdirs()) throw new IOException("cannot create " + root);
		cleanStale(root);
		File dir = new File(root, "session-" + Long.toHexString(System.nanoTime()));
		if (!dir.mkdirs()) throw new IOException("cannot create " + dir);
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
					File root = root();
					if (root.isDirectory()) cleanStale(root);
				}
			} catch (Throwable ignored) {
				// tried again when this session first writes
			}
		}, "Multi-Undo disk cleanup at start");
		t.setDaemon(true);
		t.start();
	}

	/** Deletes the folders of sessions that ended without cleaning up (Fiji crashed or was killed). */
	private static void cleanStale(File root) {
		File[] dirs = root.listFiles();
		if (dirs == null) return;
		for (File d : dirs) {
			if (!d.isDirectory() || !d.getName().startsWith("session-")) continue;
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

	private static void deleteTree(File f) {
		File[] c = f.listFiles();
		if (c != null) for (File x : c) deleteTree(x);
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
