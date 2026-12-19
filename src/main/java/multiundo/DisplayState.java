package multiundo;

import ij.CompositeImage;
import ij.ImagePlus;
import ij.gui.Overlay;
import ij.gui.Roi;
import ij.io.RoiEncoder;
import ij.process.ImageProcessor;
import ij.process.LUT;

import java.util.Arrays;

/**
 * An image's state without its pixels. The display part: display range and LUT,
 * or for composites the LUT (with its min/max) of every channel and the mode.
 * Optionally the "meta" part: selection and overlay. Small enough to keep one
 * per Brightness/Contrast step or per selection/overlay/LUT command.
 */
final class DisplayState {

	/** False for RGB images (B&C changes their pixels, there is no display state to keep). */
	final boolean hasDisplay;
	private final boolean composite;
	private final int mode;
	private final LUT[] luts;      // composite
	private final LUT lut;         // single channel
	private final double min, max; // single channel
	/** Checksum of the displayed slice's pixels: tells a display change from one that also changed pixels (B&C "Apply"). */
	private final int slice, pixelHash;
	/** pixelHash was computed (plane up to 64 MB). */
	private final boolean hashed;

	/** True if selection and overlay are part of this state (command steps; never for B&C steps). */
	final boolean hasMeta;
	private final Roi roi;
	private final Overlay overlay;
	private final boolean hideOverlay;
	private final long metaSignature;

	private DisplayState(ImagePlus imp, boolean withMeta) {
		hasDisplay = imp.getBitDepth() != 24;
		slice = imp.getCurrentSlice();
		// Runs on the event thread for every update: skipped for very large planes (Apply there is not detected).
		ImageProcessor ip0 = withMeta ? Procs.get(imp) : Procs.peek(imp);
		if (ip0 == null) throw new IllegalStateException("processor not readable now");
		hashed = hasDisplay && (long) ip0.getPixelCount() * imp.getBytesPerPixel() <= 64L * 1024 * 1024;
		pixelHash = hashed ? hash(ip0.getPixels()) : 0;
		composite = hasDisplay && imp.isComposite();
		if (!hasDisplay) {
			mode = 0;
			luts = null;
			lut = null;
			min = max = 0;
		} else if (composite) {
			CompositeImage ci = (CompositeImage) imp;
			mode = ci.getMode();
			synchronized (ci) { // getLuts() may set the LUTs up lazily: not at the same time as ImagePlus.updateImage()
				luts = ci.getLuts(); // copies, with min/max
			}
			lut = null;
			min = max = 0;
		} else {
			mode = 0;
			luts = null;
			lut = ip0.getLut() == null ? null : (LUT) ip0.getLut().clone();
			min = ip0.getMin();
			max = ip0.getMax();
		}
		hasMeta = withMeta;
		if (withMeta) {
			Roi r = imp.getRoi();
			roi = r == null ? null : (Roi) r.clone();
			Overlay o = imp.getOverlay();
			overlay = o == null ? null : o.duplicate();
			hideOverlay = imp.getHideOverlay();
			metaSignature = signature(roi, overlay, hideOverlay);
		} else {
			roi = null;
			overlay = null;
			hideOverlay = false;
			metaSignature = 0;
		}
	}

	/** Display only; null for images whose display we do not track (RGB: B&C changes their pixels). */
	static DisplayState of(ImagePlus imp) {
		if (imp == null || imp.getBitDepth() == 24 || !imp.isProcessor()) return null;
		try {
			return new DisplayState(imp, false);
		} catch (RuntimeException e) {
			return null; // image in a transitional state (e.g. a composite whose LUTs are being set up)
		}
	}

	/** Display (if any) plus selection and overlay; null only if the image cannot be read. */
	static DisplayState full(ImagePlus imp) {
		if (imp == null || !imp.isProcessor()) return null;
		try {
			return new DisplayState(imp, true);
		} catch (RuntimeException e) {
			return null;
		}
	}

	/** True if the displayed plane is the same as in {@code base} (both hashed, same slice). */
	boolean samePlaneAs(DisplayState base) {
		return base != null && hashed && base.hashed && slice == base.slice && pixelHash == base.pixelHash;
	}

	/** True if the same slice now has other pixels: a pixel edit, not a display change. */
	boolean pixelsChangedSince(DisplayState base) {
		return base != null && slice == base.slice && pixelHash != base.pixelHash;
	}

	private static int hash(Object p) {
		if (p instanceof byte[]) return Arrays.hashCode((byte[]) p);
		if (p instanceof short[]) return Arrays.hashCode((short[]) p);
		if (p instanceof float[]) return Arrays.hashCode((float[]) p);
		if (p instanceof int[]) return Arrays.hashCode((int[]) p);
		return 0;
	}

	/** Content signature of selection and overlay (Roi.equals ignores color, width, name ...). */
	private static long signature(Roi roi, Overlay overlay, boolean hide) {
		long h = hide ? 1 : 0;
		h = h * 1000003L + roiHash(roi);
		if (overlay != null) {
			int n = overlay.size();
			h = h * 1000003L + n;
			if (n <= 20000) {
				for (int i = 0; i < n; i++) h = h * 1000003L + roiHash(overlay.get(i));
			} else {
				h = h * 1000003L + roiHash(overlay.get(0));
				h = h * 1000003L + roiHash(overlay.get(n - 1));
			}
		} else {
			h = h * 1000003L - 1;
		}
		return h;
	}

	private static int roiHash(Roi r) {
		if (r == null) return 0;
		try {
			byte[] b = RoiEncoder.saveAsByteArray(r);
			if (b != null) return Arrays.hashCode(b);
		} catch (RuntimeException ignored) {
			// fall back to the shape
		}
		return r.getType() * 31 + r.getBounds().hashCode();
	}

	/** Compares the parts both states have. */
	boolean sameAs(DisplayState o) {
		if (o == null) return false;
		if (hasMeta && o.hasMeta && metaSignature != o.metaSignature) return false;
		if (hasDisplay != o.hasDisplay) return false;
		if (!hasDisplay) return true;
		if (composite != o.composite) return false;
		if (composite) {
			if (mode != o.mode || luts.length != o.luts.length) return false;
			for (int i = 0; i < luts.length; i++)
				if (!sameLut(luts[i], o.luts[i])) return false;
			return true;
		}
		return min == o.min && max == o.max && sameLut(lut, o.lut);
	}

	private static boolean sameLut(LUT a, LUT b) {
		if (a == null || b == null) return a == b;
		if (a.min != b.min || a.max != b.max) return false;
		return Arrays.equals(a.getBytes(), b.getBytes());
	}

	/** True if this state can be applied to the image as it is now (same kind and channel count). */
	boolean fits(ImagePlus imp) {
		if (!hasDisplay) return hasMeta;
		if (imp.getBitDepth() == 24 || composite != imp.isComposite()) return false;
		return !composite || ((CompositeImage) imp).getNChannels() == luts.length;
	}

	void applyTo(ImagePlus imp) {
		if (hasMeta) {
			imp.setOverlay(overlay == null ? null : overlay.duplicate());
			imp.setHideOverlay(hideOverlay);
			if (roi == null) imp.deleteRoi();
			else imp.setRoi((Roi) roi.clone());
		}
		if (!hasDisplay) {
			imp.updateAndDraw();
		} else if (composite) {
			CompositeImage ci = (CompositeImage) imp;
			LUT[] copy = new LUT[luts.length];
			for (int i = 0; i < luts.length; i++) copy[i] = (LUT) luts[i].clone();
			ci.setLuts(copy);
			ci.setMode(mode);
			ci.updateAllChannelsAndDraw();
		} else {
			ImageProcessor ip = Procs.get(imp);
			if (lut != null) ip.setLut((LUT) lut.clone());
			imp.setDisplayRange(min, max);
			imp.updateAndDraw();
		}
	}
}
