package multiundo;

import ij.gui.Roi;
import ij.measure.ResultsTable;
import ij.plugin.filter.Analyzer;
import ij.plugin.frame.RoiManager;
import ij.process.FloatPolygon;

import java.awt.Color;
import java.awt.Rectangle;
import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.Map;

/**
 * Copies of the ROI Manager list and of the Results table. Both are shared by
 * all images; a step keeps them only if it changed them. Signatures are cheap
 * checksums that tell whether the live list or table changed since a copy.
 */
final class Tables {

	private Tables() { }

	/** The ROI Manager list: clones in list order (unchanged ROIs are shared with the previous copy). */
	static final class RoiList {
		final Roi[] live;   // the manager's own objects when copied (identity only)
		final Roi[] clones;
		final long[] sigs;
		final long sig;
		final long bytes;

		RoiList(Roi[] live, Roi[] clones, long[] sigs) {
			this.live = live;
			this.clones = clones;
			this.sigs = sigs;
			this.sig = listSig(sigs);
			long b = 64;
			for (Roi r : clones) b += roiBytes(r);
			this.bytes = b;
		}
	}

	/** The Results table: a copy, or null if it is too large to keep (then only its signature). */
	static final class Results {
		final ResultsTable table;
		final long sig;
		final long bytes;

		Results(ResultsTable table, long sig, long bytes) {
			this.table = table;
			this.sig = sig;
			this.bytes = bytes;
		}
	}

	/** Larger tables (cells) are not copied: their changes cannot be undone. */
	static final long MAX_TABLE_CELLS = 5_000_000;
	/** Up to this many cells every value is part of the signature; larger tables: size, headings, first and last rows. */
	private static final long FULL_SIG_CELLS = 1_000_000;

	// ------------------------------------------------------------ ROI Manager

	private static Roi[] liveRois() {
		RoiManager m = RoiManager.getRawInstance();
		if (m == null) return new Roi[0];
		Roi[] r = m.getRoisAsArray();
		return r == null ? new Roi[0] : r;
	}

	static long rmSig() {
		Roi[] rois = liveRois();
		long[] s = new long[rois.length];
		for (int i = 0; i < rois.length; i++) s[i] = roiSig(rois[i]);
		return listSig(s);
	}

	/** Copies the live list; ROIs that did not change since {@code prev} keep their clone. */
	static RoiList copyRois(RoiList prev) {
		Roi[] live = liveRois();
		Map<Roi, Integer> at = new IdentityHashMap<>();
		if (prev != null) for (int i = 0; i < prev.live.length; i++) at.put(prev.live[i], i);
		Roi[] clones = new Roi[live.length];
		long[] sigs = new long[live.length];
		for (int i = 0; i < live.length; i++) {
			if (live[i] == null) return null; // the list is changing right now: next time
			long s = roiSig(live[i]);
			Integer j = at.get(live[i]);
			clones[i] = j != null && prev.sigs[j] == s ? prev.clones[j] : (Roi) live[i].clone();
			sigs[i] = s;
		}
		return new RoiList(live, clones, sigs);
	}

	/** Makes the manager's list equal to {@code want}. */
	static void restoreRois(RoiList want) {
		RoiManager m = RoiManager.getRawInstance();
		if (m == null) {
			if (want.clones.length == 0) return;
			m = new RoiManager();
		}
		// addRoi() adapts a ROI to the image in front (position, name, color): each one is then put back
		// exactly with setRoi()/rename(). The Recorder must not see this as user actions.
		ij.plugin.frame.Recorder.suspendRecording();
		try {
			m.reset();
			for (Roi r : want.clones) {
				int before = m.getCount();
				m.addRoi((Roi) r.clone());
				int i = m.getCount() - 1;
				if (i < before) continue;
				m.setRoi(r, i); // stores a clone
				String name = r.getName();
				if (name != null && !name.equals(m.getName(i))) m.rename(i, name);
			}
		} finally {
			ij.plugin.frame.Recorder.resumeRecording();
		}
	}

	private static long listSig(long[] sigs) {
		long h = 17 + sigs.length;
		for (long s : sigs) h = h * 1000003L + s;
		return h;
	}

	static long roiSig(Roi r) {
		if (r == null) return 0;
		long h = r.getType();
		h = h * 31 + String.valueOf(r.getName()).hashCode();
		Rectangle b = r.getBounds();
		h = h * 31 + b.x;
		h = h * 31 + b.y;
		h = h * 31 + b.width;
		h = h * 31 + b.height;
		h = h * 31 + r.getPosition();
		h = h * 31 + r.getCPosition();
		h = h * 31 + r.getZPosition();
		h = h * 31 + r.getTPosition();
		h = h * 31 + Double.hashCode(r.getStrokeWidth());
		Color c = r.getStrokeColor();
		h = h * 31 + (c == null ? 0 : c.getRGB());
		c = r.getFillColor();
		h = h * 31 + (c == null ? 0 : c.getRGB());
		h = h * 31 + r.getGroup();
		if (r instanceof ij.gui.TextRoi) h = h * 31 + String.valueOf(((ij.gui.TextRoi) r).getText()).hashCode();
		if (r instanceof ij.gui.PointRoi) h = h * 31 + ((ij.gui.PointRoi) r).getPointType() * 7 + ((ij.gui.PointRoi) r).getSize();
		FloatPolygon p = r.getFloatPolygon();
		if (p != null && p.npoints > 0) {
			h = h * 31 + Arrays.hashCode(Arrays.copyOf(p.xpoints, p.npoints));
			h = h * 31 + Arrays.hashCode(Arrays.copyOf(p.ypoints, p.npoints));
		}
		return h;
	}

	private static long roiBytes(Roi r) {
		FloatPolygon p = r.getFloatPolygon();
		return 256 + (p == null ? 0 : 8L * p.npoints);
	}

	// ---------------------------------------------------------- Results table

	private static ResultsTable liveTable() {
		return Analyzer.getResultsTable();
	}

	static long rtSig() {
		ResultsTable rt = liveTable();
		if (rt == null) return 1;
		synchronized (rt) {
			int n = rt.size();
			String[] heads = rt.getHeadings();
			long h = 31L + n;
			h = h * 31 + Arrays.hashCode(heads);
			if (n == 0) return h;
			int cols = rt.getLastColumn() + 1;
			if ((long) n * Math.max(1, cols) <= FULL_SIG_CELLS) {
				for (int c = 0; c < cols; c++) {
					if (!rt.columnExists(c)) continue;
					double[] v = rt.getColumnAsDoubles(c);
					h = h * 1000003L + Arrays.hashCode(v);
					// text cells (NaN as numbers)
					for (int i = 0; i < n; i++) if (Double.isNaN(v[i])) h = h * 31 + String.valueOf(rt.getStringValue(c, i)).hashCode();
				}
				for (int i = 0; i < n; i++) {
					String l = rt.getLabel(i);
					if (l != null) h = h * 31 + l.hashCode();
				}
			} else {
				h = h * 31 + String.valueOf(rt.getRowAsString(0)).hashCode();
				h = h * 31 + String.valueOf(rt.getRowAsString(n - 1)).hashCode();
				if (n > 1) h = h * 31 + String.valueOf(rt.getRowAsString(n / 2)).hashCode();
			}
			return h;
		}
	}

	static Results copyResults() {
		ResultsTable rt = liveTable();
		long sig = rtSig();
		if (rt == null) return new Results(null, sig, 0);
		synchronized (rt) {
			long cells = (long) rt.size() * (rt.getLastColumn() + 2);
			if (cells > MAX_TABLE_CELLS) return new Results(null, sig, 0);
			return new Results((ResultsTable) rt.clone(), sig, 8 * cells + 1024);
		}
	}

	/**
	 * Makes the Results table equal to {@code want}: the system table itself is refilled, never replaced
	 * (a replaced table no longer matches the Results window, and the next Measure asks "Save measurements?").
	 */
	static void restoreResults(Results want) {
		if (want.table == null) return;
		ResultsTable rt = liveTable();
		if (rt == null) return;
		ResultsTable w = want.table;
		synchronized (rt) {
			rt.reset();
			// Same columns at the same places: Measure relies on its standard columns (it resets a table without them).
			rt.setDefaultHeadings();
			int cols = w.getLastColumn() + 1;
			for (int c = 0; c < cols; c++) if (w.columnExists(c)) rt.setHeading(c, w.getColumnHeading(c));
			for (int i = 0; i < w.size(); i++) {
				rt.incrementCounter();
				String label = w.getLabel(i);
				if (label != null) rt.setLabel(label, i);
				for (int c = 0; c < cols; c++) {
					if (!w.columnExists(c)) continue;
					double v = w.getValueAsDouble(c, i);
					String s = Double.isNaN(v) ? w.getStringValue(c, i) : null;
					if (s != null && !s.equals("NaN")) rt.setValue(c, i, s);
					else rt.setValue(c, i, v);
				}
			}
		}
		boolean open = ij.WindowManager.getWindow("Results") != null;
		if (rt.size() > 0 || open) rt.show("Results");
	}
}
