package multiundo;

import ij.ImagePlus;
import ij.macro.Interpreter;
import ij.process.ImageProcessor;

import java.awt.Rectangle;
import java.lang.ref.WeakReference;
import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * ImagePlus.getProcessor() is not a plain getter: it sets the processor's line width (to the global
 * one) and its rectangle. A macro drawing with setLineWidth() keeps using that same processor, so a
 * call from our image listener in between would make its next lines thin. Listener code therefore
 * puts back what getProcessor() changed, on a processor seen before at a command's boundary.
 */
final class Procs {

	private static final Map<ImagePlus, WeakReference<ImageProcessor>> known =
		Collections.synchronizedMap(new WeakHashMap<>());

	private Procs() { }

	/** At a command's start/end or a restore (changing the drawing state is fine there): remembered. */
	static ImageProcessor get(ImagePlus imp) {
		ImageProcessor ip = imp.getProcessor();
		if (ip != null) known.put(imp, new WeakReference<>(ip));
		return ip;
	}

	/**
	 * From a listener, at any moment: the processor with its line width, rectangle and mask as they were.
	 * Null if that cannot be done now (a macro runs and this processor was never seen).
	 */
	static ImageProcessor peek(ImagePlus imp) {
		if (!imp.isProcessor()) return null;
		final ImageProcessor[] ip = new ImageProcessor[1];
		if (!keeping(imp, () -> ip[0] = imp.getProcessor())) return null;
		if (ip[0] != null && ip[0] != knownOf(imp)) known.put(imp, new WeakReference<>(ip[0]));
		return ip[0];
	}

	private static ImageProcessor knownOf(ImagePlus imp) {
		WeakReference<ImageProcessor> r = known.get(imp);
		return r == null ? null : r.get();
	}

	/**
	 * Runs {@code r} (which may call getProcessor() or getStack()), then puts back line width, rectangle and
	 * mask of the processor a macro may be drawing with. False, and {@code r} not run, if a macro runs and
	 * that processor was never seen (its state cannot be put back).
	 */
	static boolean keeping(ImagePlus imp, Runnable r) {
		ImageProcessor k = knownOf(imp);
		// Replaced meanwhile by a command of a running macro (8-bit, Crop ...): the new one is unknown, not now.
		if (k != null && Interpreter.getInstance() != null && (k.getWidth() != imp.getWidth() || k.getHeight() != imp.getHeight()
			|| k.getBitDepth() != imp.getBitDepth())) return false;
		if (k == null) {
			if (Interpreter.getInstance() != null) return false; // a macro may be drawing with it: not now
			r.run();
			ImageProcessor ip = imp.isProcessor() ? imp.getProcessor() : null; // no macro: harmless
			if (ip != null) known.put(imp, new WeakReference<>(ip));
			return true;
		}
		int width = k.getLineWidth();
		Rectangle rect = k.getRoi();
		ImageProcessor mask = k.getMask();
		try {
			r.run();
		} finally {
			// Only undo what getProcessor() did (it sets the global line width): a width the macro set meanwhile stays.
			int now = k.getLineWidth();
			if (now != width && now == ij.gui.Line.getWidth()) k.setLineWidth(width);
			k.setRoi(rect);
			if (mask != null) k.setMask(mask);
		}
		return true;
	}
}
