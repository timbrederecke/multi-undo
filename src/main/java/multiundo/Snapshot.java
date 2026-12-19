package multiundo;

import ij.CompositeImage;
import ij.ImagePlus;
import ij.ImageStack;
import ij.gui.Overlay;
import ij.gui.Roi;
import ij.measure.Calibration;
import ij.process.ImageProcessor;
import ij.process.LUT;

/**
 * Complete copy of an ImagePlus' undoable state: pixels/stack, dimensions,
 * position, calibration, ROI, overlay, LUT(s), display range, title and info.
 * Uses only public ImageJ 1 API.
 */
final class Snapshot {

	final int imageId;
	private final String title;
	/** Pixels, released by the garbage collector before the JVM runs out of memory. */
	private final Ref soft;
	/** Held strongly while a restore is about to use it (see pin). */
	private ImageStack strong;
	/** Held strongly while this is the newest step of its image (see hold): never less than ImageJ's one level. */
	private ImageStack held;
	private boolean used;
	/** Set when the GC has released the pixels (polled from QUEUE, so the reference itself is not touched). */
	volatile boolean released;

	/** Released snapshot references arrive here. */
	static final java.lang.ref.ReferenceQueue<ImageStack> QUEUE = new java.lang.ref.ReferenceQueue<>();

	static final class Ref extends java.lang.ref.SoftReference<ImageStack> {
		final Snapshot owner;

		Ref(ImageStack s, Snapshot owner) {
			super(s, QUEUE);
			this.owner = owner;
		}
	}

	/** Marks every snapshot whose pixels the GC released since the last call. */
	static void pollReleased() {
		java.lang.ref.Reference<? extends ImageStack> r;
		while ((r = QUEUE.poll()) != null) if (r instanceof Ref) ((Ref) r).owner.released = true;
	}

	private final int nChannels, nSlices, nFrames;
	private final int c, z, t;
	private final boolean hyperStack;
	private final Calibration calibration;
	private final Roi roi;
	private final Overlay overlay;
	private final boolean hideOverlay;
	private final String info;
	// single-channel display
	private final LUT lut;
	private final double displayMin, displayMax;
	// composite display
	private final boolean composite;
	private final int compositeMode;
	private final LUT[] luts;
	private final String activeChannels;

	/** Unsaved changes and file of the image (a re-opened original must still ask to be saved). */
	private final boolean changes;
	private final ij.io.FileInfo fileInfo;

	/** Bytes of memory counted for this snapshot by MultiUndo (0 once the pixels are on disk). */
	long bytes;
	/** Bytes of its pixels, wherever they are. */
	final long size;
	/** 0: the whole stack; else this one plane only (a brush stroke). */
	final int plane;
	private final int stackSize, width, height, bitDepth;
	/** The pixels moved to disk (see DiskStore), or null. */
	private volatile DiskStore.Stored disk;

	private Snapshot(ImagePlus imp, int plane, boolean shallow) {
		imageId = imp.getID();
		title = imp.getTitle();
		changes = imp.changes;
		fileInfo = imp.getOriginalFileInfo();
		this.plane = plane;
		ImageStack live = imp.getStack();
		stackSize = live.getSize();
		width = live.getWidth();
		height = live.getHeight();
		bitDepth = imp.getBitDepth();
		ImageStack copy;
		if (plane > 0) {
			copy = new ImageStack(width, height, live.getColorModel());
			copy.addSlice(live.getSliceLabel(plane), live.getProcessor(plane).duplicate().getPixels());
		} else if (shallow) {
			// An image that is being closed: its arrays are no longer changed, no copy is needed.
			copy = new ImageStack(width, height, live.getColorModel());
			for (int i = 1; i <= stackSize; i++) copy.addSlice(live.getSliceLabel(i), live.getPixels(i));
		} else {
			copy = live.duplicate();
		}
		soft = new Ref(copy, this);
		held = copy; // a new snapshot belongs to the newest step
		nChannels = imp.getNChannels();
		nSlices = imp.getNSlices();
		nFrames = imp.getNFrames();
		c = imp.getChannel();
		z = imp.getSlice();
		t = imp.getFrame();
		hyperStack = imp.isHyperStack();
		calibration = imp.getCalibration().copy();
		Roi r = imp.getRoi();
		roi = r == null ? null : (Roi) r.clone();
		Overlay o = imp.getOverlay();
		overlay = o == null ? null : o.duplicate();
		hideOverlay = imp.getHideOverlay();
		info = imp.getInfoProperty();
		ImageProcessor ip = Procs.get(imp);
		composite = imp.isComposite();
		if (composite) {
			CompositeImage ci = (CompositeImage) imp;
			compositeMode = ci.getMode();
			synchronized (ci) { // lazy LUT setup: not at the same time as ImagePlus.updateImage()
				luts = ci.getLuts(); // getLuts() returns copies incl. min/max
			}
			activeChannels = ci.getActiveChannels() == null ? null : new String(toChars(ci.getActiveChannels()));
			lut = null;
			displayMin = displayMax = 0;
		} else {
			compositeMode = 0;
			luts = null;
			activeChannels = null;
			lut = ip.getLut() == null ? null : (LUT) ip.getLut().clone();
			displayMin = ip.getMin();
			displayMax = ip.getMax();
		}
		size = plane > 0 ? (long) width * height * imp.getBytesPerPixel() : estimateBytes(imp);
		bytes = size;
	}

	/** False once the pixels were released to free memory (or used). */
	boolean alive() {
		return !used && (strong != null || held != null || !released || disk != null);
	}

	/** True if the pixels are still there right now (asks the reference itself). */
	boolean hasPixels() {
		return !used && (strong != null || held != null || soft.get() != null || disk != null);
	}

	/** Holds the pixels strongly until they are used; false if already released. */
	boolean pin() {
		if (used) return false;
		if (strong == null) strong = held != null ? held : soft.get();
		if (strong == null && disk != null) {
			try {
				strong = DiskStore.read(disk);
			} catch (java.io.IOException e) {
				// The file is unreadable or gone (e.g. the system cleaned the temp folder): this step is lost.
				readFailed = true;
				DiskStore.delete(disk);
				disk = null;
				released = true;
				return false;
			} catch (OutOfMemoryError e) {
				return false;
			}
		}
		return strong != null;
	}

	/** A disk write of this (closed image) snapshot is queued. */
	volatile boolean spillQueued;

	/** Reading it back from disk failed: the step is gone. */
	volatile boolean readFailed;

	/** Would have to be read back from disk to be used. */
	boolean needsRead() {
		return !used && strong == null && held == null && soft.get() == null && disk != null;
	}

	/** Gives up what pin() read back from disk (the undo did not happen). */
	void unpin() {
		strong = null; // in memory: still held softly (or by hold)
	}

	/** Newest step of its image: keep the pixels whatever the memory. */
	void hold() {
		if (!used && held == null) {
			held = soft.get();
			if (held == null && disk == null) released = true;
		}
	}

	/** No longer the newest step: the GC may release the pixels again. */
	void unhold() {
		held = null;
	}

	/** Test hook: behave as if the garbage collector had released the pixels. */
	void clearForTest() {
		if (strong == null && held == null) { // the GC cannot release what is held strongly
			soft.clear();
			released = true;
		}
	}

	private ImageStack take() {
		if (!used && strong == null && held == null && soft.get() == null && disk != null) pin();
		ImageStack s = used ? null : (strong != null ? strong : held != null ? held : soft.get());
		DiskStore.delete(disk);
		disk = null;
		if (s == null) throw new IllegalStateException("snapshot released or already used");
		used = true;
		strong = null;
		held = null;
		soft.clear();
		return s;
	}

	static Snapshot of(ImagePlus imp) {
		return new Snapshot(imp, 0, false);
	}

	/** One plane only (before a brush stroke on it). */
	static Snapshot ofPlane(ImagePlus imp, int plane) {
		return new Snapshot(imp, plane, false);
	}

	/** An image that is being closed: its pixel arrays are kept, not copied. */
	static Snapshot ofClosing(ImagePlus imp) {
		return new Snapshot(imp, 0, true);
	}

	/** The same kind (whole stack or the same plane) of {@code imp} now: the way back of an undo or redo. */
	static Snapshot like(Snapshot s, ImagePlus imp) {
		return s != null && s.plane > 0 ? ofPlane(imp, s.plane) : of(imp);
	}

	/** The pixels while they are in memory (null if on disk only, released or used). */
	ImageStack memoryStack() {
		return used ? null : (strong != null ? strong : held != null ? held : soft.get());
	}

	boolean onDisk() {
		return disk != null;
	}

	/** The pixels are on disk now: memory is given up (MultiUndo adjusts its count). */
	boolean attachDisk(DiskStore.Stored s) {
		if (used || disk != null) {
			DiskStore.delete(s);
			return false;
		}
		disk = s;
		strong = null;
		held = null;
		soft.clear();
		return true;
	}

	/** No longer needed: frees memory and deletes its file. */
	void discard() {
		used = true;
		strong = null;
		held = null;
		soft.clear();
		DiskStore.delete(disk);
		disk = null;
	}

	/** Bytes a snapshot of this image will occupy. */
	static long estimateBytes(ImagePlus imp) {
		return (long) imp.getSizeInBytes();
	}

	/**
	 * Writes this snapshot back into {@code imp}. The stored stack is handed
	 * over, so a snapshot can be restored only once.
	 */
	void restoreInto(ImagePlus imp) {
		ImageStack stack = take();
		if (plane > 0) {
			restorePlane(imp, stack);
			return;
		}
		Roi r0 = imp.getRoi(); // a floating paste: abort it (as ImageJ's undo does), never commit it
		if (r0 != null && r0.getPasteMode() != Roi.NOT_PASTING) r0.abortPaste();
		imp.deleteRoi();
		imp.setStack(stack, nChannels, nSlices, nFrames);
		imp.setOpenAsHyperStack(hyperStack);
		imp.setCalibration(calibration);
		if (info != null) imp.setProperty("Info", info);
		// The title stays: a Rename or Save As after this snapshot is not undone (its file is the new one).
		if (composite && imp.isComposite()) {
			CompositeImage ci = (CompositeImage) imp;
			ci.setLuts(luts);
			ci.setMode(compositeMode);
			if (activeChannels != null) setActiveChannels(ci, activeChannels);
		} else if (!composite) {
			ImageProcessor ip = Procs.get(imp);
			if (lut != null && imp.getBitDepth() != 24) ip.setLut(lut);
			if (imp.getBitDepth() != 24) imp.setDisplayRange(displayMin, displayMax);
		}
		imp.setPosition(c, z, t);
		imp.setOverlay(overlay);
		imp.setHideOverlay(hideOverlay);
		if (roi != null) imp.setRoi(roi);
		imp.changes = true;
		imp.updateAndRepaintWindow();
	}

	/** Writes one plane back into the existing pixel array (the image keeps its stack and processors). */
	private void restorePlane(ImagePlus imp, ImageStack saved) {
		ImageStack st = imp.getStack();
		if (st.getSize() < plane || st.getWidth() != width || st.getHeight() != height || imp.getBitDepth() != bitDepth)
			throw new IllegalStateException("image size changed since the stroke");
		Object src = saved.getPixels(1), dst = st.getPixels(plane);
		if (dst == null) throw new IllegalStateException("no pixels in plane " + plane);
		System.arraycopy(src, 0, dst, 0, java.lang.reflect.Array.getLength(src));
		imp.changes = true;
		if (imp.isComposite()) ((CompositeImage) imp).updateAllChannelsAndDraw();
		else imp.updateAndDraw();
	}

	/** True if this snapshot's image came from the same file as {@code fi}. */
	boolean sameFile(ij.io.FileInfo fi) {
		return MultiUndo.sameFile(fileInfo, fi);
	}

	/**
	 * Builds a new, not yet shown ImagePlus from this snapshot (for images
	 * that were closed). The stored stack is handed over.
	 */
	ImagePlus recreate() {
		if (plane > 0) throw new IllegalStateException("a plane snapshot cannot be re-opened");
		ImagePlus imp = new ImagePlus(title, take());
		imp.setDimensions(nChannels, nSlices, nFrames);
		imp.setOpenAsHyperStack(hyperStack);
		imp.setCalibration(calibration);
		if (info != null) imp.setProperty("Info", info);
		if (composite && nChannels > 1) {
			CompositeImage ci = new CompositeImage(imp, compositeMode);
			if (luts != null && luts.length == nChannels) ci.setLuts(luts);
			ci.setMode(compositeMode);
			if (activeChannels != null) setActiveChannels(ci, activeChannels);
			imp = ci;
		} else if (imp.getBitDepth() != 24) {
			if (lut != null) imp.getProcessor().setLut(lut);
			imp.setDisplayRange(displayMin, displayMax);
		}
		imp.setPosition(c, z, t);
		imp.setOverlay(overlay);
		imp.setHideOverlay(hideOverlay);
		if (roi != null) imp.setRoi(roi);
		if (fileInfo != null) imp.setFileInfo(fileInfo);
		// Closed and re-opened by us: count it as changed unless it was saved, so closing it asks.
		imp.changes = changes || fileInfo == null;
		return imp;
	}

	/**
	 * True if {@code imp} still has the same pixels, dimensions, type and
	 * spatial calibration as this snapshot (used to drop steps that changed nothing,
	 * e.g. a cancelled dialog).
	 */
	boolean sameContentAs(ImagePlus imp) {
		ImageStack stack = used ? null : (strong != null ? strong : held != null ? held : soft.get());
		if (stack == null) return false;
		ImageStack s = imp.getStack();
		if (plane > 0) {
			if (s.getSize() < plane || s.getWidth() != width || s.getHeight() != height || imp.getBitDepth() != bitDepth) return false;
			return samePixels(s.getPixels(plane), stack.getPixels(1));
		}
		if (s.getSize() != stack.getSize() || s.getWidth() != stack.getWidth()
			|| s.getHeight() != stack.getHeight() || s.getBitDepth() != stack.getBitDepth()
			|| imp.getNChannels() != nChannels || imp.getNSlices() != nSlices || imp.getNFrames() != nFrames)
			return false;
		Calibration cal = imp.getCalibration();
		if (cal.pixelWidth != calibration.pixelWidth || cal.pixelHeight != calibration.pixelHeight
			|| cal.pixelDepth != calibration.pixelDepth || !cal.getUnit().equals(calibration.getUnit()))
			return false;
		for (int i = 1; i <= s.getSize(); i++)
			if (!samePixels(s.getPixels(i), stack.getPixels(i))) return false;
		return true;
	}

	private static boolean samePixels(Object a, Object b) {
		if (a instanceof byte[]) return b instanceof byte[] && java.util.Arrays.equals((byte[]) a, (byte[]) b);
		if (a instanceof short[]) return b instanceof short[] && java.util.Arrays.equals((short[]) a, (short[]) b);
		if (a instanceof float[]) return b instanceof float[] && java.util.Arrays.equals((float[]) a, (float[]) b);
		if (a instanceof int[]) return b instanceof int[] && java.util.Arrays.equals((int[]) a, (int[]) b);
		return false;
	}

	private static char[] toChars(boolean[] active) {
		char[] s = new char[active.length];
		for (int i = 0; i < active.length; i++) s[i] = active[i] ? '1' : '0';
		return s;
	}

	private static void setActiveChannels(CompositeImage ci, String s) {
		boolean[] active = ci.getActiveChannels();
		if (active == null) return;
		for (int i = 0; i < active.length && i < s.length(); i++) active[i] = s.charAt(i) == '1';
	}
}
