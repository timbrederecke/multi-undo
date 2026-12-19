package multiundo;

import ij.IJ;
import ij.ImagePlus;
import ij.Prefs;
import ij.WindowManager;
import ij.gui.GenericDialog;
import ij.plugin.PlugIn;

/**
 * Menu entry point (see plugins.config): start, redo, reopen, options, status.
 */
public class MultiUndoPlugin implements PlugIn {

	@Override
	public void run(String arg) {
		boolean wasActive = MultiUndo.getInstance() != null;
		if (java.awt.GraphicsEnvironment.isHeadless()) {
			System.err.println("Multi-Undo: not started (headless)");
			return;
		}
		MultiUndo mu = MultiUndo.install();
		switch (arg) {
			case "start":
				IJ.showStatus("Multi-Undo active (limit " + MultiUndo.mb(mu.limitBytes()) + ")");
				break;
			case "redo":
				mu.redo();
				break;
			case "reopen":
				mu.reopenClosed();
				break;
			case "options":
				options(mu);
				break;
			case "status":
				if (!wasActive) IJ.log("Multi-Undo was NOT active before this command - check that macros/AutoRun/Multi_Undo.ijm"
					+ " is installed (ImageJ 1: StartupMacros.txt), see the README");
				status(mu);
				break;
			default:
				IJ.error("Multi Undo", "Unknown argument: " + arg);
		}
	}

	private void options(MultiUndo mu) {
		GenericDialog gd = new GenericDialog("Multi Undo Options");
		gd.addCheckbox("Enabled", mu.isEnabled());
		gd.addNumericField("Memory limit", mu.getPercent(), 0, 4, "% of Java heap ("
			+ MultiUndo.mb(Runtime.getRuntime().maxMemory()) + ")");
		gd.addNumericField("Largest image with undo", mu.getMaxImageMB(), 0, 6, "MB (larger: ImageJ's own single undo)");
		gd.addNumericField("Disk space for older steps", mu.getDiskGB(), 0, 4, "GB (0 = memory only; folder: " + DiskStore.root() + ")");
		gd.addNumericField("Closed images to keep", mu.getKeepClosed(), 0, 4, "(Edit > Multi Undo > Reopen Closed Image)");
		gd.addTextAreas(Prefs.get(MultiUndo.PREF_IGNORE, ""), null, 6, 40);
		gd.addMessage("Additional commands that do not change images\n(one per line, exact menu name, e.g. 'Measure').");
		gd.addCheckbox("Debug log", mu.isDebug());
		gd.showDialog();
		if (gd.wasCanceled()) return;
		boolean enabled = gd.getNextBoolean();
		double pct = gd.getNextNumber();
		double maxMb = gd.getNextNumber();
		double diskGb = gd.getNextNumber();
		double keep = gd.getNextNumber();
		if (Double.isNaN(pct) || pct < 1 || pct > 50) {
			IJ.error("Multi Undo", "Memory limit must be between 1 and 50 %.");
			return;
		}
		Prefs.set(MultiUndo.PREF_ENABLED, enabled);
		Prefs.set(MultiUndo.PREF_PERCENT, pct);
		if (!Double.isNaN(maxMb) && maxMb >= 1) Prefs.set(MultiUndo.PREF_MAX_IMAGE_MB, maxMb);
		if (!Double.isNaN(diskGb) && diskGb >= 0) Prefs.set(MultiUndo.PREF_DISK_GB, diskGb);
		if (!Double.isNaN(keep) && keep >= 0) Prefs.set(MultiUndo.PREF_KEEP_CLOSED, Math.min(50, Math.round(keep)));
		Prefs.set(MultiUndo.PREF_IGNORE, gd.getNextText().trim().replace("\n", ","));
		Prefs.set(MultiUndo.PREF_DEBUG, gd.getNextBoolean());
		mu.loadPrefs();
		mu.setEnabled(enabled);
	}

	private void status(MultiUndo mu) {
		ImagePlus imp = WindowManager.getCurrentImage();
		String s = "Multi-Undo " + MultiUndo.VERSION + " " + (mu.isEnabled() ? "enabled" : "disabled")
			+ ", " + MultiUndo.mb(mu.usedBytes()) + " of " + MultiUndo.mb(mu.limitBytes()) + " used, "
			+ MultiUndo.mb(mu.diskBytes()) + " on disk, " + mu.closedCount() + " closed image(s) to reopen";
		if (imp != null)
			s += "; \"" + imp.getTitle() + "\": " + mu.undoCount(imp.getID()) + " undo, "
				+ mu.redoCount(imp.getID()) + " redo";
		IJ.log(s);
		if (!mu.lastNotice().isEmpty()) IJ.log("  last message: " + mu.lastNotice());
		IJ.showStatus(s);
	}
}
