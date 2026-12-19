package multiundo;

import ij.CommandListener;
import ij.Executer;
import ij.IJ;
import ij.ImageListener;
import ij.ImagePlus;
import ij.ImageStack;
import ij.Menus;
import ij.Prefs;
import ij.Undo;
import ij.WindowManager;
import ij.plugin.frame.ContrastAdjuster;

import java.awt.EventQueue;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Hashtable;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Multi-level, per-image undo/redo for ImageJ 1 commands.
 * <p>
 * Hooks in only through {@link Executer#addCommandListener},
 * {@link ImagePlus#addImageListener} and a {@link java.awt.Toolkit} AWTEventListener
 * (mouse presses of paint tools, window closing): before every modifying command
 * a {@link Snapshot} of the active image is stored; the "Undo" command is
 * intercepted and answered from that history. Paint strokes copy the plane they
 * paint on; ROI Manager and Results changes are copied (see {@link Tables});
 * older snapshots may move to disk ({@link DiskStore}). Other interactive changes
 * are left to ImageJ's own single undo.
 */
public final class MultiUndo implements CommandListener, ImageListener {

	static final String PREF_PERCENT = "multiundo.percent";
	static final String PREF_IGNORE = "multiundo.ignore";
	static final String PREF_ENABLED = "multiundo.enabled";
	static final String PREF_DEBUG = "multiundo.debug";
	static final String PREF_MAX_IMAGE_MB = "multiundo.maxImageMB";
	static final String PREF_DISK_GB = "multiundo.diskGB";
	static final String PREF_KEEP_CLOSED = "multiundo.keepClosed";

	/** Disk space always left free when moving undo steps to disk. */
	private static final long MIN_FREE_DISK = 2L << 30;
	/** A brush stroke ends this long after the mouse button is released and the image stopped changing. */
	static final int STROKE_QUIET_MS = 300;

	/** Image events this long after a step or restore are attributed to it, not to the user. */
	private static final long GRACE_MS = 1000;

	/** Steps longer than this do not close the windows they created on Undo (see applyUndo). */
	static final long LONG_STEP_MS = 5000;

	/** Commands that do not change the active image (exact command names). */
	static final String[] DEFAULT_IGNORE = {
		// our own commands
		"Redo", "Multi Undo Options...", "Multi Undo Status", "Start Multi Undo", "Reopen Closed Image",
		// file
		"Open...", "Open Next", "Open Recent", "Import...", "Save", "Close", "Close All", "Quit",
		"Page Setup...", "Print...",
		// view / navigation
		"In [+]", "Out [-]", "Original Scale", "View 100%", "To Selection", "Scale to Fit", "Set... ",
		"Next Slice [>]", "Previous Slice [<]", "Set Slice...", "Start Animation [\\]", "Stop Animation",
		"Animation Options...", "Show Info...", "Show All", "Put Behind [tab]", "Main Window [enter]",
		"Tile", "Cascade", "Synchronize Windows", "Orthogonal Views",
		// tools that only open a dialog / window
		"Brightness/Contrast...", "Window/Level...", "Color Balance...", "Threshold...", "Color Threshold...",
		"Channels Tool...", "Color Picker...", "ROI Manager...", "Results...", "Record...", "Monitor Memory...",
		"Capture Screen", "Startup...", "Find Commands...", "Command Finder", "Search...",
		// measurements
		"Measure", "Set Measurements...", "Clear Results", "Summarize", "Distribution...", "Histogram",
		"Plot Profile", "Surface Plot...", "Plot Z-axis Profile",
		// selections only (the ROI is not worth a pixel snapshot)
		"Select All", "Select None", "Restore Selection",
	};

	/** Command classes that never change the active image. */
	private static final String[] IGNORE_CLASS_PREFIXES = {
		"multiundo.", "ij.plugin.filter.Writer", "ij.plugin.Zoom", "ij.plugin.frame.",
		"ij.plugin.WindowOrganizer", "ij.plugin.Animator", "ij.plugin.Options", "ij.plugin.Memory",
		"ij.plugin.BrowserLauncher", "ij.plugin.Hotkeys",
	};

	/** Ignored commands that open images (importers, new images): they note what they open, see mark(). */
	private static final String[] OPENER_CLASS_PREFIXES = {
		"ij.plugin.FolderOpener", "ij.plugin.Raw", "ij.plugin.TextReader", "ij.plugin.TextFileReader", "ij.plugin.URLOpener",
		"ij.plugin.ListVirtualStack", "ij.plugin.FileInfoVirtualStack", "ij.plugin.AVI_Reader", "ij.plugin.XY_Reader",
		"ij.plugin.HyperStackMaker", "ij.plugin.NewPlugin", "ij.plugin.Clipboard(\"show", "ij.plugin.Commands(\"new\")",
		"ij.plugin.Commands(\"open\")", "ij.plugin.SimpleCommands(\"import\")", "ij.plugin.SimpleCommands(\"table\")",
		"loci.plugins.LociImporter", "loci.plugins.in.",
	};

	private static MultiUndo instance;

	private final Map<Integer, Deque<Step>> undo = new HashMap<>();
	private final Map<Integer, Deque<Step>> redo = new HashMap<>();
	/** Every step that holds snapshots, oldest first (for eviction). */
	private final List<Step> allSteps = new ArrayList<>();
	/** Images changed by the user without a command since their last snapshot. */
	private final Set<Integer> dirty = new HashSet<>();
	private final Set<String> ignore = new HashSet<>();
	/** Pixel checksum of each image right after our last step or restore. */
	private final Map<Integer, Long> stateHash = new HashMap<>();
	/** Images above this size are not checksummed; a flagged change is then trusted. */
	private static final long MAX_HASH_BYTES = 512L * 1024 * 1024;
	/** The running recorded step of each thread (a macro's commands group into it). */
	private final Map<Thread, Step> current = new HashMap<>();
	/** Incremented by clearAll(): steps of an older generation were cleared while they ran. */
	private long generation;
	/** Last slice seen in an update, per image (scrolling is not an edit). */
	private final Map<Integer, Integer> lastSlice = new HashMap<>();
	/** Images that opened while several commands ran (see opened). */
	private final Set<Integer> ambiguousOpen = new HashSet<>();
	/** Images this class is opening or closing itself (their events are not attributed to steps). */
	private final Set<Integer> openingByUs = new HashSet<>();
	private final Set<Integer> closingByUs = new HashSet<>();
	/** Last known display (range/LUTs) of each image, to detect Brightness/Contrast changes. */
	private final Map<Integer, DisplayState> displayBase = new HashMap<>();
	/** Display changes closer together than this form one undo step (one slider drag). */
	private static final long DISPLAY_MERGE_MS = 1500;
	/** Window operations collected under the lock, run after it is released. */
	private final List<Runnable> pendingUi = new ArrayList<>();
	/** Steps (recorded or markers) that are running or ended less than GRACE_MS ago. */
	private final List<Step> recent = new ArrayList<>();
	private long totalBytes;
	private volatile long restoreEnd;
	/**
	 * Undo/redo run here, one after the other, never under a lock held by ImageJ:
	 * replacing or closing a window waits for the event thread (Window.dispose).
	 */
	private final java.util.concurrent.ExecutorService restorer =
		java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
			Thread t = new Thread(r, "Multi-Undo restore");
			t.setDaemon(true);
			return t;
		});
	/** Undo/redo jobs submitted and not finished (guarded by this). */
	private int restoresPending;
	/** The macro (Interpreter) that was running when each image opened; null value = none. */
	private final Map<Integer, Object> openedBy = new HashMap<>();
	/** The event dispatch thread, seen in image events (to avoid waiting while it waits for us). */
	private volatile Thread edtThread;
	private volatile boolean enabled = true;
	private volatile double percent = 25;
	/** Larger images get no copy: ImageJ's own undo stays for them (a multi-GB copy before every command is too slow). */
	private volatile double maxImageMB = 2048;
	private volatile boolean debug;
	/** Disk space for undo steps moved out of memory (GB, 0 = never use the disk). */
	private volatile double diskGB = 20;
	/** Closed images kept for Reopen Closed Image. */
	private volatile int keepClosed = 5;

	/** Last known ROI Manager list and Results table (the state before the next change). */
	private volatile Tables.RoiList rmKnown;
	private volatile Tables.Results rtKnown;
	/** Images closed by the user, oldest first (each a step holding the image in "closed"). */
	private final List<Step> closedImages = new ArrayList<>();
	/** Images the user is closing right now (window close button, File > Close): a copy of their state. */
	private final Map<Integer, Closing> closing = new HashMap<>();
	/** The brush stroke in progress (event thread), or null. */
	private Step stroke;
	/** The newest step that only changed ROI Manager / Results: later changes merge into it while something runs. */
	private Step tableTop;
	/** Above this size the end of a brush stroke takes no checksum of the image. */
	static final long STROKE_HASH_BYTES = 64L << 20;
	/** "Results too large" was said (once until the table is small again). */
	private boolean tooLargeNoted;
	private volatile boolean polling = true;

	private static final class Closing {
		final Snapshot snap;
		final long time = System.currentTimeMillis();
		final java.awt.Point location;

		Closing(Snapshot snap, java.awt.Point location) {
			this.snap = snap;
			this.location = location;
		}
	}

	/** Moves pixels of closed images to disk without holding up the user. */
	private final java.util.concurrent.ExecutorService diskWriter =
		java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
			Thread t = new Thread(r, "Multi-Undo disk");
			t.setDaemon(true);
			return t;
		});

	private final java.awt.event.AWTEventListener awtListener = e -> {
		try {
			awtEvent(e);
		} catch (Throwable t) {
			error("error in " + e.getID() + " event: " + t);
		}
	};

	private MultiUndo() {
		loadPrefs();
	}

	/** Registers the listeners once; later calls only return the instance. */
	public static synchronized MultiUndo install() {
		if (instance == null) {
			instance = new MultiUndo();
			int[] ids = WindowManager.getIDList();
			if (ids != null) for (int id : ids) {
				instance.rememberDisplay(WindowManager.getImage(id));
				instance.openedBy.put(id, null);
			}
			Executer.addCommandListener(instance);
			ImagePlus.addImageListener(instance);
			try {
				instance.rmKnown = Tables.copyRois(null);
				instance.rtKnown = Tables.copyResults();
			} catch (Throwable e) {
				instance.error("cannot read ROI Manager / Results: " + e);
			}
			java.awt.Toolkit.getDefaultToolkit().addAWTEventListener(instance.awtListener,
				java.awt.AWTEvent.MOUSE_EVENT_MASK | java.awt.AWTEvent.WINDOW_EVENT_MASK);
			final MultiUndo mu = instance;
			Thread poll = new Thread(() -> {
				while (mu.polling) {
					try {
						Thread.sleep(500);
						mu.pollTables();
					} catch (InterruptedException e) {
						return;
					} catch (Throwable e) {
						mu.error("error in table check: " + e);
					}
				}
			}, "Multi-Undo tables");
			poll.setDaemon(true);
			poll.start();
			DiskStore.cleanStaleLater();
		}
		return instance;
	}

	public static synchronized MultiUndo getInstance() {
		return instance;
	}

	public static synchronized void uninstall() {
		if (instance == null) return;
		Executer.removeCommandListener(instance);
		ImagePlus.removeImageListener(instance);
		java.awt.Toolkit.getDefaultToolkit().removeAWTEventListener(instance.awtListener);
		instance.polling = false;
		instance.clearAll();
		instance.restorer.shutdown();
		instance.diskWriter.shutdown();
		instance = null;
	}

	// ---------------------------------------------------------------- settings

	void loadPrefs() {
		percent = Prefs.get(PREF_PERCENT, 25);
		enabled = Prefs.get(PREF_ENABLED, true);
		debug = Prefs.get(PREF_DEBUG, false);
		maxImageMB = Prefs.get(PREF_MAX_IMAGE_MB, 2048);
		diskGB = Math.max(0, Prefs.get(PREF_DISK_GB, 20));
		keepClosed = (int) Math.max(0, Math.min(50, Prefs.get(PREF_KEEP_CLOSED, 5)));
		synchronized (this) {
			ignore.clear();
			ignore.addAll(Arrays.asList(DEFAULT_IGNORE));
			for (String s : Prefs.get(PREF_IGNORE, "").split("[,\n]")) {
				s = s.trim();
				if (!s.isEmpty()) ignore.add(s);
			}
		}
	}

	double getPercent() { return percent; }
	double getMaxImageMB() { return maxImageMB; }
	double getDiskGB() { return diskGB; }
	int getKeepClosed() { return keepClosed; }
	long diskBytes() { return DiskStore.used(); }
	synchronized int closedCount() {
		closedImages.removeIf(s -> s.closed.isEmpty());
		return closedImages.size();
	}
	boolean isEnabled() { return enabled; }
	boolean isDebug() { return debug; }

	void setEnabled(boolean b) {
		if (b) synchronized (this) {
			// Images opened meanwhile are the user's, not some macro's (see openedBy).
			int[] ids = WindowManager.getIDList();
			if (ids != null) for (int id : ids) {
				openedBy.put(id, null);
				rememberDisplay(image(id));
			}
		}
		if (b) {
			// Changes to the ROI Manager / Results meanwhile are the new start state.
			rmKnown = Tables.copyRois(rmKnown);
			rtKnown = Tables.copyResults();
		}
		enabled = b;
		if (!b) clearAll();
	}

	/** Test hook: memory limit in bytes; -1 = from the percentage. */
	static volatile long testLimit = -1;

	long limitBytes() {
		if (testLimit >= 0) return testLimit;
		return (long) (Runtime.getRuntime().maxMemory() * (percent / 100.0));
	}

	/** Test hook: behave as if the GC had released the pixels of the step at {@code depth} in the undo stack. */
	synchronized void releaseForTest(int id, int depth) {
		holdTops();
		Deque<Step> d = undo.get(id);
		if (d == null) return;
		int i = 0;
		for (Step s : d) {
			if (i++ == depth) {
				for (Snapshot x : s.before.values()) x.clearForTest();
				return;
			}
		}
	}

	synchronized boolean dirtyForTest(int id) { return dirty.contains(id); }

	synchronized int recentForTest() { return recent.size(); }

	synchronized int heldForTest() { return heldTops.size(); }

	synchronized long usedBytes() {
		sweep();
		return totalBytes;
	}

	/** Waits until every queued undo/redo has updated the windows. */
	boolean awaitRestore(long ms) {
		try {
			restorer.submit(() -> { }).get(ms, java.util.concurrent.TimeUnit.MILLISECONDS);
			return true;
		} catch (Exception e) {
			return false;
		}
	}

	synchronized int undoCount(int imageId) { return size(undo.get(imageId)); }

	synchronized int redoCount(int imageId) { return size(redo.get(imageId)); }

	private static int size(Deque<Step> d) { return d == null ? 0 : d.size(); }

	boolean isIgnored(String cmd) {
		synchronized (this) {
			if (ignore.contains(cmd)) return true;
		}
		Hashtable<?, ?> table = Menus.getCommands();
		Object cls = table == null ? null : table.get(cmd);
		if (cls != null) {
			String c = cls.toString();
			for (String p : IGNORE_CLASS_PREFIXES)
				if (c.startsWith(p)) return true;
			for (String p : OPENER_CLASS_PREFIXES)
				if (c.startsWith(p)) return true;
		}
		return false;
	}

	/**
	 * Commands that leave the pixels alone: they get a light step (selection, overlay,
	 * display) instead of a full copy. Should one change pixels after all, the image is
	 * marked dirty and its checksum sends the next Cmd+Z to ImageJ's own undo first.
	 */
	static final String[] LIGHT_CLASSES = {
		// selection / overlay / LUT commands (ImageJ sets up Undo.ROI / OVERLAY for them)
		"ij.plugin.Selection", "ij.plugin.RoiEnlarger", "ij.plugin.RoiRotator", "ij.plugin.RoiScaler",
		"ij.plugin.OverlayCommands", "ij.plugin.OverlayLabels", "ij.plugin.LutLoader",
		"ij.plugin.filter.ThresholdToSelection",
		// make new images, leave the source alone (the checksum notices if one does not)
		"ij.plugin.Duplicator", "ij.plugin.ZProjector", "ij.plugin.filter.ParticleAnalyzer",
		// read-only: measure, analyze, export, view
		"ij.plugin.filter.Analyzer", "ij.plugin.filter.AVI_Writer",
		"ij.plugin.filter.RoiWriter", "ij.plugin.filter.XYWriter", "ij.plugin.filter.LutViewer",
		"ij.plugin.filter.Info", "ij.plugin.filter.LineGraphAnalyzer", "ij.plugin.filter.FractalBoxCounter",
		"ij.plugin.filter.Printer", "ij.plugin.Histogram", "ij.plugin.Stack_Statistics", "ij.plugin.BatchMeasure",
		"ij.plugin.XYCoordinates", "ij.plugin.StackWriter", "ij.plugin.MeasurementsWriter", "ij.plugin.TextWriter",
		"ij.plugin.ScreenGrabber", "ij.plugin.Orthogonal_Views", "ij.plugin.Profiler", "ij.plugin.ZAxisProfiler",
		"ij.plugin.SurfacePlotter", "ij.plugin.GelAnalyzer",
	};

	/** Light commands by name (built into ImageJ's menus, or Fiji plugins). */
	static final String[] LIGHT_NAMES = {
		"Copy", "Show LUT", "Find Maxima...", "Measure Stack...", "Image to Results",
		"Volume Viewer", "Interactive 3D Surface Plot", "Coloc 2", "Bio-Formats Exporter",
	};

	/** Test hook: extra light command names. */
	static final Set<String> extraLight = java.util.Collections.synchronizedSet(new HashSet<>());

	static boolean isLight(String cmd) {
		if (Arrays.asList(LIGHT_NAMES).contains(cmd) || extraLight.contains(cmd)) return true;
		Hashtable<?, ?> table = Menus.getCommands();
		Object cls = table == null ? null : table.get(cmd);
		if (cls == null) return false;
		String c = cls.toString();
		int p = c.indexOf('(');
		// Not light although the class is: Flatten replaces a stack's pixels.
		if (p >= 0 && c.substring(p).contains("flatten")) return false;
		if (p >= 0) c = c.substring(0, p);
		return Arrays.asList(LIGHT_CLASSES).contains(c.trim());
	}

	// ---------------------------------------------------------- CommandListener

	@Override
	public String commandExecuting(String cmd) {
		if (!enabled || cmd == null) return cmd;
		try {
			// A command (or the next Undo) must see the image after a queued undo/redo, not before it.
			waitForRestores(null);
			if ((cmd.equals("Close") || cmd.equals("Close All")) && !onMacroThread()) {
				if (cmd.equals("Close")) {
					// File > Close closes the front window: the current image, unless a text or tool window is in front
					java.awt.Window w = WindowManager.getActiveWindow();
					if (w == null || w instanceof ij.gui.ImageWindow) prepareClose(WindowManager.getCurrentImage());
				} else {
					int[] ids = WindowManager.getIDList();
					if (ids != null) for (int id : ids) prepareClose(image(id));
				}
			}
			if (cmd.equals("Undo")) {
				pollTables(); // ROI Manager / Results changes not seen yet are the newest step
				if (undo()) {
					// What Executer does for a command that runs (we swallow it): record it, release the keys.
					if (ij.plugin.frame.Recorder.record && !Thread.currentThread().getName().startsWith("Run$_"))
						ij.plugin.frame.Recorder.recordString(ij.plugin.frame.Recorder.scriptMode()
							? "IJ.run(\"Undo\");\n" : "run(\"Undo\");\n");
					IJ.setKeyUp(IJ.ALL_KEYS);
					return null;
				}
				ImagePlus cur = WindowManager.getCurrentImage();
				if (cur != null && undoCount(cur.getID()) == 0) {
					String why = noticeById.get(cur.getID());
					IJ.showStatus("Multi-Undo: no step for \"" + cur.getTitle() + "\" - ImageJ's own undo"
						+ (why == null ? "" : " (" + why + ")"));
				}
				mark(cmd); // ImageJ's own undo: its image updates are not user edits
				return cmd;
			}
			if (isIgnored(cmd)) {
				mark(cmd);
				return cmd;
			}
			ImagePlus imp = WindowManager.getCurrentImage();
			// An image another thread is still processing: ImageJ refuses the command anyway ("locked").
			if (imp != null && !busy(imp)) record(cmd, imp, isLight(cmd));
			else mark(cmd);
		} catch (Throwable e) {
			// Never break a command because of the undo bookkeeping.
			error("error in commandExecuting(" + cmd + "): " + e);
			if (debug) IJ.handleException(e);
		}
		return cmd;
	}

	/** Commands that may open images: names, importer classes, the user's own ignore entries. */
	boolean opensImages(String cmd) {
		if (Arrays.asList("Open...", "Open Next", "Open Recent", "Import...", "Revert").contains(cmd)) return true;
		synchronized (this) {
			if (ignore.contains(cmd) && !Arrays.asList(DEFAULT_IGNORE).contains(cmd)) return true;
		}
		Hashtable<?, ?> table = Menus.getCommands();
		Object cls = table == null ? null : table.get(cmd);
		if (cls == null) return true; // unknown (a Fiji or third-party command): it may open images
		String c = cls.toString();
		for (String p : OPENER_CLASS_PREFIXES) if (c.startsWith(p)) return true;
		for (String p : IGNORE_CLASS_PREFIXES) if (c.startsWith(p)) return false;
		return !Arrays.asList(DEFAULT_IGNORE).contains(cmd);
	}

	/**
	 * Starts an empty step for a command we do not record, so that the image
	 * updates it causes are not taken for interactive edits.
	 */
	private synchronized void mark(String cmd) {
		long now = System.currentTimeMillis();
		recent.removeIf(s -> !s.running() && now - s.endTime >= GRACE_MS);
		Thread th = Thread.currentThread();
		for (Step s : recent) if (s.thread == th && s.running()) return;
		// A synchronous IJ.run() on a long-lived (macro) thread: cover only the grace period.
		Step m = new Step(cmd, th);
		m.marker = true;
		m.opensImages = opensImages(cmd);
		// Only the macro's own thread runs inside IJ.run(): a menu command elsewhere gets a watched marker.
		startStep(m, EventQueue.isDispatchThread() || (IJ.macroRunning() && th.getName().startsWith("Run$_")), false);
	}

	private synchronized void record(String cmd, ImagePlus imp, boolean light) {
		sweep();
		Thread th = Thread.currentThread();
		boolean edt = EventQueue.isDispatchThread();
		// A paint macro tool's own commands during its stroke (Fiji's alt-key color pick runs Clear, Select None):
		// part of the stroke, whose copy of the plane covers them.
		Step sk = stroke;
		if (!edt && sk != null && !sk.finished && !sk.released && sk.origin == imp.getID() && th.getName().startsWith("Run$_")
			&& System.currentTimeMillis() - sk.startTime < 5000) return;
		Step step;
		boolean newStep;
		Step cur = current.get(th);
		if (!edt && cur != null && cur.running() && IJ.macroRunning()) {
			step = cur;                // nested IJ.run(), or the next command of a macro/script
			newStep = false;
		} else {
			step = new Step(cmd, th);
			step.origin = imp.getID();
			newStep = true;
		}
		int id = imp.getID();
		if (step.before.containsKey(id)) return;
		if (newStep) startStep(step, edt, true);
		// An image this step opened itself: undo closes it, no snapshot needed (temporary images of a macro).
		if (step.openAtStart != null && !step.openAtStart.contains(id)) return;
		if (step.overflow) {
			discardImage(id);
			return;
		}
		if (light) {
			recordLight(step, cmd, imp, newStep);
			return;
		}
		if (imp.getStack().isVirtual()) {
			discardImage(id);
			notice(id, "\"" + imp.getTitle() + "\" is a virtual stack - '" + cmd + "' cannot be undone");
			log("skip " + cmd + ": virtual stack");
			return;
		}

		long need = Snapshot.estimateBytes(imp);
		long limit = Math.min(limitBytes(), (long) (maxImageMB * 1024 * 1024));
		if (need > limit) {
			discardImage(id);
			notice(id, "\"" + imp.getTitle() + "\" (" + mb(need) + ") is larger than the per-image undo limit of "
				+ mb(limit) + " - only ImageJ's own single undo for it (Edit > Multi Undo > Multi Undo Options...)");
			log("skip " + cmd + ": " + mb(need) + " > " + mb(limit));
			return;
		}
		if (!heapHasRoom(need, step, true)) {
			discardImage(id);
			notice(id, "not enough free memory to keep \"" + imp.getTitle() + "\" - '" + cmd + "' cannot be undone");
			log("skip " + cmd + ": not enough free heap for " + mb(need));
			return;
		}
		limit = limitBytes();
		evict(need, limit, step);
		if (totalBytes + need > limit) {
			// This step alone (a macro touching many images) outgrows the limit: it cannot be undone at all.
			overflow(step, id, limit);
			return;
		}
		if (need > 256L << 20) IJ.showStatus("Multi-Undo: saving undo state (" + mb(need) + ")...");
		Snapshot snap;
		try {
			snap = Snapshot.of(imp);
		} catch (OutOfMemoryError e) {
			discardImage(id);
			notice(id, "out of memory for snapshot - history of \"" + imp.getTitle() + "\" cleared");
			return;
		}
		if (step.before.isEmpty() && step.after.isEmpty() && step.lightAtStart.isEmpty()) step.command = cmd;
		step.before.put(id, snap);
		totalBytes += snap.bytes;
		snapshotsTaken++;
		if (!step.lightAtStart.containsKey(id)) {
			DisplayState ls = DisplayState.full(imp);
			if (ls != null) step.lightAtStart.put(id, ls);
		}
		if (!allSteps.contains(step)) allSteps.add(step);
		push(undo, id, step);
		capDepth(id, step);
		clearRedo(id);
		dirty.remove(id);
		log("record '" + cmd + "' on " + imp.getTitle() + " (" + mb(snap.bytes) + ", total " + mb(totalBytes)
			+ ", undo " + undoCount(id) + ")" + (newStep ? "" : " [grouped into '" + step.command + "']"));
	}

	/** Snapshots taken so far (for tests: light commands must not take any). */
	volatile long snapshotsTaken;

	/** A command that leaves the pixels alone: only selection, overlay and display are kept. */
	private void recordLight(Step step, String cmd, ImagePlus imp, boolean newStep) {
		int id = imp.getID();
		if (!step.lightAtStart.containsKey(id)) {
			DisplayState ls = DisplayState.full(imp);
			if (ls == null) return;
			step.lightAtStart.put(id, ls);
		}
		// Safety net: should the command change pixels after all, the checksum hands Cmd+Z to ImageJ first.
		if (!stateHash.containsKey(id) && !imp.getStack().isVirtual()) rememberHash(imp);
		if (stateHash.containsKey(id)) dirty.add(id);
		if (step.before.isEmpty() && step.after.isEmpty() && step.lightAtStart.size() == 1) step.command = cmd;
		if (!allSteps.contains(step)) allSteps.add(step);
		push(undo, id, step);
		capDepth(id, step);
		clearRedo(id);
		log("record light '" + cmd + "' on " + imp.getTitle() + (newStep ? "" : " [grouped into '" + step.command + "']"));
	}

	/** Gives up a step that does not fit: the images it touched lose their history (it no longer matches them). */
	private void overflow(Step step, int id, long limit) {
		step.overflow = true;
		step.openAtStart = null; // no undo either for the images it creates
		Set<Integer> ids = new LinkedHashSet<>(step.before.keySet());
		ids.add(id);
		for (int i : ids) discardImage(i);
		dropAll(step);
		ImagePlus imp = image(id);
		notice(id, "'" + step.command + "' needs more than the undo limit of " + mb(limit)
			+ " - it cannot be undone" + (imp == null ? "" : " (history of \"" + imp.getTitle() + "\" cleared)"));
		log("overflow '" + step.command + "': " + ids.size() + " images, limit " + mb(limit));
	}

	/** True when a pool thread has finished its task and waits for the next (it lives on, but its step is over). */
	private static boolean idleInPool(Thread t) {
		Thread.State st = t.getState();
		if (st != Thread.State.WAITING && st != Thread.State.TIMED_WAITING) return false;
		for (StackTraceElement e : t.getStackTrace()) {
			String c = e.getClassName(), m = e.getMethodName();
			if (c.equals("java.util.concurrent.ThreadPoolExecutor") && m.equals("getTask")) return true;
			if (c.equals("java.util.concurrent.ForkJoinPool") && m.equals("awaitWork")) return true;
		}
		return false;
	}

	private void startStep(final Step step, boolean endsNow, boolean recording) {
		step.generation = generation;
		if (recording) {
			current.put(step.thread, step);
			step.openAtStart = openIds();
			// Images the running macro opened before its first command are its own, not the user's.
			// Only on the macro's own thread (IJ.run names it "Run$_..."), never for a menu command
			// the user runs while some macro waits or runs elsewhere.
			Object macro = ij.macro.Interpreter.getInstance();
			if (macro != null && IJ.macroRunning() && step.thread.getName().startsWith("Run$_")
				&& !EventQueue.isDispatchThread())
				step.openAtStart.removeIf(i -> !openedBy.containsKey(i) || openedBy.get(i) == macro);
		} else if (!endsNow && step.opensImages) {
			step.openAtStart = openIds(); // a command such as File > Open: the images it opens are noted at its end
		}
		recent.add(step);
		if (endsNow) {
			if (!recording) step.endTime = System.currentTimeMillis(); // a recorded one runs until stepFinished
			// IJ.run() on the event thread (a button of a plugin window): the command runs right now,
			// synchronously; the step is finished once the current event is handled.
			if (recording) finishOnEdtLater(step);
			return;
		}
		Thread watcher = new Thread(() -> {
			// The step ends with its thread, or when a pooled thread (SciJava, script editor) goes back to its pool.
			try {
				while (step.thread.isAlive() && !idleInPool(step.thread)) step.thread.join(50);
			} catch (InterruptedException ignored) {
				Thread.currentThread().interrupt();
			}
			stepFinished(step);
		}, "Multi-Undo watcher: " + step.command);
		watcher.setDaemon(true);
		watcher.start();
	}

	/** Ends an event-thread step once the event thread is no longer inside the command (a modal dialog of the
	 *  command runs a nested event loop, which would otherwise end the step too early). */
	private void finishOnEdtLater(Step step) {
		EventQueue.invokeLater(() -> {
			if (insideCommand()) {
				javax.swing.Timer t = new javax.swing.Timer(200, e -> finishOnEdtLater(step));
				t.setRepeats(false);
				t.start();
			} else {
				finishOffEdt(step);
			}
		});
	}

	/**
	 * stepFinished() looks up the open images in WindowManager, whose lock Quit holds while its "Save changes?"
	 * dialog waits for the event thread: never from the event thread itself.
	 */
	private void finishOffEdt(Step step) {
		step.released = true; // the event thread left the command: Cmd+Z may end the step at once (handlesUndo)
		Thread t = new Thread(() -> stepFinished(step), "Multi-Undo step end");
		t.setDaemon(true);
		t.start();
	}

	private static boolean insideCommand() {
		for (StackTraceElement f : Thread.currentThread().getStackTrace()) {
			String c = f.getClassName();
			if (c.equals("ij.Executer") || (c.equals("ij.IJ") && f.getMethodName().startsWith("run"))) return true;
		}
		return false;
	}

	private void stepFinished(Step step) {
		boolean recorded;
		// ROI Manager / Results changed by the step: copied here, outside the lock (the manager has locks of its own).
		Tables.RoiList rmSeen = rmKnown;
		Tables.Results rtSeen = rtKnown;
		Tables.RoiList rmNew = null;
		Tables.Results rtNew = null;
		if (!step.finished && enabled) try {
			if (rmSeen != null && Tables.rmSig() != rmSeen.sig) rmNew = Tables.copyRois(rmSeen);
			if (rtSeen != null && Tables.rtSig() != rtSeen.sig) rtNew = Tables.copyResults();
		} catch (Throwable e) {
			error("cannot read ROI Manager / Results: " + e);
		}
		// The open images, looked up before taking our lock: WindowManager's lock may be held by Quit, which waits
		// for the event thread, which may wait for our lock.
		Map<Integer, ImagePlus> frozen = step.finished ? null : openImages();
		ImagePlus curAtEnd = step.finished ? null : WindowManager.getCurrentImage();
		synchronized (this) {
			framesFrozen = frozen;
			currentFrozen = curAtEnd;
			try {
				if (step.finished) return;
				step.finished = true;
				boolean wasStroke = stroke == step;
				if (wasStroke) stroke = null;
				if (!enabled || step.generation != generation) { // switched off (and cleared) while it ran
					if (current.get(step.thread) == step) current.remove(step.thread);
					step.endTime = System.currentTimeMillis();
					unholdAll(step);
					return;
				}
				if (step.marker) {
					step.endTime = System.currentTimeMillis();
					// Images opened by this command (File > Open ...) belong to no recorded step running meanwhile.
					if (step.openAtStart != null) for (int id : openIds()) if (!step.openAtStart.contains(id)) ambiguousOpen.add(id);
					step.openAtStart = null;
					// Measure, Clear Results ...: an undo step of their own on the current image.
					if ((rmNew != null || rtNew != null) && rmKnown == rmSeen && rtKnown == rtSeen) {
						ImagePlus cur = currentImage();
						tableStep(step.command, rmNew, rtNew, cur, false);
					}
					return;
				}
				step.endTime = System.currentTimeMillis();
				if (current.get(step.thread) == step) current.remove(step.thread);
				trackOpenedAndClosed(step);
				Set<Integer> touched = new HashSet<>(step.before.keySet());
				touched.addAll(step.lightAtStart.keySet());
				boolean pixelsByLight = dropIfUnchanged(step);
				absorbTableStep(step);
				if ((rmNew != null || rtNew != null) && rmKnown == rmSeen && rtKnown == rtSeen)
					applyTables(step, rmNew, rtNew, step.origin == 0 ? null : image(step.origin));
				recorded = !step.isEmpty() && !pixelsByLight;
				step.endTime = System.currentTimeMillis(); // the grace period starts after the (long) compare
				for (Map.Entry<Integer, Snapshot> e : step.before.entrySet()) {
					ImagePlus imp = image(e.getKey());
					// A brush stroke ends on the event thread: no checksum over a large stack there (no freeze per stroke).
					if (imp != null && e.getValue().plane > 0 && imp.getSizeInBytes() > STROKE_HASH_BYTES) {
						stateHash.remove(e.getKey());
						rememberDisplay(imp);
					} else {
						rememberState(imp);
					}
				}
				// The step end is a command boundary: take up the (maybe replaced) processor, then the display it shows.
				// A stroke's tool may still be drawing: there only the careful read.
				touched.addAll(step.created);
				touched.addAll(step.displayBefore.keySet());
				for (int id : touched) {
					ImagePlus imp = image(id);
					if (imp == null || underConstruction(imp)) continue;
					if (!wasStroke && imp.isProcessor()) Procs.get(imp);
					rememberDisplay(imp);
				}
				holdTops();
			} finally {
				framesFrozen = null;
				currentFrozen = null;
			}
		}
		// Our history now covers this step; ImageJ's own buffer must only hold
		// interactive edits made after it (see "dirty"). Undo.reset() alone keeps
		// "Add Selection" and compound filters, so the buffer is first set to nothing.
		if (recorded) EventQueue.invokeLater(() -> {
			ImagePlus cur = WindowManager.getCurrentImage();
			if (cur != null) Undo.setup(Undo.NOTHING, cur);
			Undo.reset();
		});
	}

	/** Open images as stepFinished saw them before taking the lock (only for the thread holding it). */
	private Map<Integer, ImagePlus> framesFrozen;
	private ImagePlus currentFrozen;

	private static Map<Integer, ImagePlus> openImages() {
		Map<Integer, ImagePlus> m = new HashMap<>();
		int[] ids = WindowManager.getIDList();
		if (ids != null) for (int id : ids) {
			ImagePlus imp = WindowManager.getImage(id);
			if (imp != null) m.put(id, imp);
		}
		return m;
	}

	/** image(id), without WindowManager's lock while stepFinished holds ours. */
	private ImagePlus image(int id) {
		Map<Integer, ImagePlus> f = framesFrozen;
		if (f != null && Thread.holdsLock(this)) return f.get(id);
		return WindowManager.getImage(id);
	}

	private ImagePlus currentImage() {
		if (framesFrozen != null && Thread.holdsLock(this)) return currentFrozen;
		return WindowManager.getCurrentImage();
	}

	private Set<Integer> openIds() {
		Map<Integer, ImagePlus> f = framesFrozen;
		if (f != null && Thread.holdsLock(this)) return new HashSet<>(f.keySet());
		Set<Integer> s = new HashSet<>();
		int[] ids = WindowManager.getIDList();
		if (ids != null) for (int id : ids) s.add(id);
		return s;
	}

	/** Opened by a command (File > Open ...) on another thread that is still running. */
	private boolean openedByRunningMarker(int id, Step step) {
		for (Step s : recent)
			if (s.marker && s.running() && s.thread != step.thread && s.openAtStart != null && !s.openAtStart.contains(id)) return true;
		return false;
	}

	/** An image read from a file (drag and drop meanwhile) is not a result of a command that opens nothing. */
	private boolean openedFromFile(int id, Step step) {
		ImagePlus imp = image(id);
		// (a single image cannot be virtual; getStack() on it would call getProcessor(), see Procs)
		if (imp == null || imp.getStackSize() > 1 && imp.getStack().isVirtual()) return false;
		ij.io.FileInfo fi = imp.getOriginalFileInfo();
		if (fi == null || fi.fileName == null || fi.fileName.isEmpty() || fi.directory == null || fi.directory.isEmpty()
			|| ij.macro.Interpreter.isBatchMode() || step.thread.getName().startsWith("Run$_")) return false;
		// The same file as an image the step worked on (Make Composite copies the file info): its result.
		for (Snapshot s : step.before.values()) if (s.sameFile(fi)) return false;
		for (Snapshot s : step.closed.values()) if (s.sameFile(fi)) return false;
		ImagePlus o = image(step.origin);
		if (o != null && o != imp && sameFile(o.getOriginalFileInfo(), fi)) return false;
		return true;
	}

	static boolean sameFile(ij.io.FileInfo a, ij.io.FileInfo b) {
		return a != null && b != null && a.fileName != null && a.fileName.equals(b.fileName)
			&& a.directory != null && a.directory.equals(b.directory);
	}

	/**
	 * Compares the open images with those at the step's start: images that
	 * appeared were created by the step (undo closes them); recorded images that
	 * disappeared were closed by it, e.g. by Split Channels (undo re-opens them).
	 */
	private void trackOpenedAndClosed(Step step) {
		if (step.openAtStart == null || step.overflow) return;
		Set<Integer> now = openIds();
		// Images closed by the step without a copy (Images to Stack, Merge Channels with "create"...): undo
		// could not bring them back, so the step is not kept at all - as without this plugin.
		for (int id : step.openAtStart) {
			if (now.contains(id) || step.before.containsKey(id) || closingByUs.contains(id)) continue;
			if (image(id) != null) continue;
			boolean createsImages = false;
			for (int n : now) if (!step.openAtStart.contains(n) && !openingByUs.contains(n)) createsImages = true;
			if (!createsImages) break; // only closed: nothing to undo for those anyway
			log("'" + step.command + "' closed image " + id + " without a copy - not undoable");
			// The images it changed in place no longer match their history.
			for (int b : new ArrayList<>(step.before.keySet())) discardImage(b);
			final String c = step.command;
			notice(step.origin, "'" + c + "' closed images it did not copy - it cannot be undone");
			step.openAtStart = null;
			evictStep(step, null);
			return;
		}
		for (int id : new ArrayList<>(step.before.keySet())) {
			if (now.contains(id)) continue;
			Snapshot snap = step.before.remove(id);
			step.closed.put(id, snap);
			Deque<Step> u = undo.remove(id);
			if (u != null) u.remove(step);
			step.parked.put(id, new Step.Parked(u, redo.remove(id)));
			stateHash.remove(id);
			dirty.remove(id);
			log("'" + step.command + "' closed image " + id);
		}
		for (int id : now) {
			if (step.openAtStart.contains(id) || openingByUs.contains(id)) continue;
			// Not ours for sure, or it has a life of its own already: never claim it (undo would close it).
			boolean ownHistory = (undo.get(id) != null && !undo.get(id).isEmpty())
				|| (redo.get(id) != null && !redo.get(id).isEmpty()) || dirty.contains(id);
			if (ambiguousOpen.contains(id) || ownHistory || openedFromFile(id, step) || openedByRunningMarker(id, step)) {
				log("'" + step.command + "': image " + id + " opened meanwhile, not attributed");
				continue;
			}
			ImagePlus imp = image(id);
			step.created.add(id);
			push(undo, id, step);
			log("'" + step.command + "' created " + (imp == null ? id : imp.getTitle()));
		}
		if (!step.created.isEmpty() || !step.closed.isEmpty()) {
			if (!allSteps.contains(step)) allSteps.add(step);
		}
		step.openAtStart = null;
	}

	/** True while a recorded step that will decide about this image is still running. */
	private boolean pendingFor(int id) {
		for (Step s : recent)
			if (!s.marker && s.running() && s.before.containsKey(id)) return true;
		for (Step s : allSteps)
			if (s.closed.containsKey(id)) return true;
		return false;
	}

	/**
	 * Per image: pixels changed - a full step (its start selection/display is
	 * applied after the pixels on undo); only selection, overlay or display
	 * changed - a light step without pixels; nothing changed - dropped.
	 * @return true if a light command changed pixels after all (ImageJ's own undo must stay)
	 */
	private boolean dropIfUnchanged(Step step) {
		boolean lightChangedPixels = false;
		Set<Integer> ids = new LinkedHashSet<>(step.before.keySet());
		ids.addAll(step.lightAtStart.keySet());
		for (int id : ids) {
			ImagePlus imp = image(id);
			if (imp == null) { // closed during the step (a closed recorded image is in step.closed by now)
				step.lightAtStart.remove(id);
				continue;
			}
			Snapshot snap = step.before.get(id);
			if (snap != null && !snap.alive()) { // released while the command ran: it needed the memory
				lightChangedPixels = true; // keep ImageJ's own undo of this command
				continue; // sweep() removes the step
			}
			// Edit > Paste: the pixels are written later, on the event thread (a floating paste): a pixel step.
			if (snap != null && imp.getRoi() != null && imp.getRoi().getPasteMode() != ij.gui.Roi.NOT_PASTING) continue;
			if (snap != null && !snap.sameContentAs(imp)) {
				if (snap.hasPixels()) continue; // a real pixel step
				lightChangedPixels = true; // released just now: keep ImageJ's undo, sweep() removes the step
				continue;
			}
			if (snap == null) { // light command: did it leave the pixels alone after all?
				Long h = stateHash.get(id);
				if (h == null) {
					// No checksum (image too large or virtual): ImageJ's own undo stays in any case,
					// and a changed displayed slice sends the next Cmd+Z there.
					lightChangedPixels = true;
					DisplayState ls = step.lightAtStart.get(id), cur = DisplayState.of(imp);
					if (ls != null && cur != null && cur.pixelsChangedSince(ls)) {
						dirty.add(id);
						log("light command '" + step.command + "' changed pixels of " + imp.getTitle() + " - left to ImageJ's undo");
					}
				} else if (dirty.contains(id)) {
					if (h != checksum(imp)) {
						lightChangedPixels = true;
						log("light command '" + step.command + "' changed pixels of " + imp.getTitle() + " - left to ImageJ's undo");
					} else {
						dirty.remove(id);
					}
				}
			}
			if (snap != null) {
				step.before.remove(id);
				totalBytes -= snap.bytes;
			}
			DisplayState start = step.lightAtStart.remove(id);
			DisplayState end = start == null ? null : DisplayState.full(imp);
			if (start != null && end != null && !start.sameAs(end)) {
				step.displayBefore.put(id, start);
				log("'" + step.command + "' changed selection/overlay/display of " + imp.getTitle() + " (undo "
					+ undoCount(id) + ")");
			} else {
				Deque<Step> d = undo.get(id);
				if (d != null) d.remove(step);
				log("no change by '" + step.command + "' on " + imp.getTitle() + " - step dropped");
			}
		}
		if (step.isEmpty()) allSteps.remove(step);
		return lightChangedPixels;
	}

	// ------------------------------------------------- ROI Manager and Results

	/**
	 * Records ROI Manager / Results changes made outside any command (the manager's
	 * buttons, table edits) as a step on the current image.
	 */
	void pollTables() {
		if (!enabled) return;
		Tables.RoiList rmSeen;
		Tables.Results rtSeen;
		synchronized (this) {
			if (busyForTables()) return;
			rmSeen = rmKnown;
			rtSeen = rtKnown;
		}
		if (rmSeen == null || rtSeen == null) { // not read yet (the list was changing): the starting point
			Tables.RoiList rm = rmSeen == null ? Tables.copyRois(null) : null;
			Tables.Results rt = rtSeen == null ? Tables.copyResults() : null;
			synchronized (this) {
				if (rmKnown == null) rmKnown = rm;
				if (rtKnown == null) rtKnown = rt;
			}
			return;
		}
		Tables.RoiList rmNew = Tables.rmSig() != rmSeen.sig ? Tables.copyRois(rmSeen) : null;
		Tables.Results rtNew = Tables.rtSig() != rtSeen.sig ? Tables.copyResults() : null;
		if (rmNew == null && rtNew == null) return;
		// Looked up before taking our lock (WindowManager's lock may be held by Quit waiting for the event thread).
		ImagePlus cur = WindowManager.getCurrentImage();
		synchronized (this) {
			if (busyForTables() || rmKnown != rmSeen || rtKnown != rtSeen) return; // next time
			String name = rmNew != null ? "ROI Manager" : "Results";
			long now = System.currentTimeMillis();
			for (Step s : recent)
				if (s.marker && !s.running() && now - s.endTime < 700 && !s.command.equals("Undo") && !s.command.equals("Redo")) name = s.command;
			tableStep(name, rmNew, rtNew, cur, true);
		}
	}

	/** Not now: a restore runs, or a command started recently and still runs (its end records the change). */
	private boolean busyForTables() {
		long now = System.currentTimeMillis();
		if (restoreEnd == Long.MAX_VALUE || now - restoreEnd < GRACE_MS || restoresPending > 0) return true;
		for (Step s : recent) if (s.running() && now - s.startTime < 3000) return true;
		return false;
	}

	/**
	 * A table step made while {@code step} ran, directly on top of it (a macro measuring while it works):
	 * becomes part of {@code step}, so one Cmd+Z takes back the whole macro.
	 */
	private void absorbTableStep(Step step) {
		Step t = tableTop;
		Deque<Step> d = undo.get(step.origin);
		if (t == null || t == step || d == null || d.peek() != t || t.startTime < step.startTime) return;
		if (step.rmBefore != null || step.rtBefore != null) return;
		Iterator<Step> it = d.iterator();
		it.next();
		if (!it.hasNext() || it.next() != step) return;
		d.pop();
		allSteps.remove(t);
		step.rmBefore = t.rmBefore;
		step.rmSigNow = t.rmSigNow;
		step.rtBefore = t.rtBefore;
		step.rtSigNow = t.rtSigNow;
		t.rmBefore = null;
		t.rtBefore = null;
		if (!allSteps.contains(step)) allSteps.add(step);
		tableTop = null;
	}

	/**
	 * The macro, script or command running now (a recorded step, or the thread of an IJ1 macro that ran a command
	 * a moment ago: IJ.macroRunning() is only true inside its run() calls), or null.
	 */
	private Object runningWork() {
		for (Step s : recent) if (s.running() && !s.marker && active(s.thread)) return s;
		for (Step s : recent)
			if (s.marker && s.thread != null && s.thread.getName().startsWith("Run$_") && active(s.thread)) return s.thread;
		return null;
	}

	private static boolean stillRuns(Object work) {
		return work instanceof Step ? ((Step) work).running() && active(((Step) work).thread)
			: work instanceof Thread && active((Thread) work);
	}

	/**
	 * Really working, not just alive: never the event thread (IJ.run renames it "Run$_AWT-EventQueue"),
	 * a pooled thread waiting for work, or the thread of a plugin window (Threshold, B&C) waiting for clicks.
	 */
	private static boolean active(Thread t) {
		if (t == null || !t.isAlive() || t.getName().contains("AWT-EventQueue") || idleInPool(t)) return false;
		Thread.State st = t.getState();
		// Plugin windows wait for clicks with an untimed wait(); a timed one (RoiManager's IJ.wait) is still work.
		if (st == Thread.State.WAITING)
			for (StackTraceElement e : t.getStackTrace()) if (e.getClassName().startsWith("ij.plugin.frame.")) return false;
		return true;
	}

	/** A step that only changed the ROI Manager / Results, on image {@code imp}. */
	private void tableStep(String name, Tables.RoiList rmNew, Tables.Results rtNew, ImagePlus imp, boolean fromPoll) {
		int id = imp == null ? 0 : imp.getID();
		// A macro or plugin that measures again and again: one step, not one per poll.
		Step t = tableTop;
		Deque<Step> d = undo.get(id);
		long since = System.currentTimeMillis() - (t == null ? 0 : t.endTime);
		// Merged while the macro/command it was made during still works, or while changes come poll after poll
		// (a macro using setResult/roiManager without run(); the poll right after a macro ended).
		// Separate user actions (Measure, Add, Delete ...) stay separate steps.
		if (t != null && t.origin == id && d != null && d.peek() == t && t.hasTables()
			&& (t.during != null && stillRuns(t.during) || fromPoll && t.byPoll && since < 800)) {
			applyTables(t, rmNew, rtNew, imp);
			t.endTime = System.currentTimeMillis();
			return;
		}
		Step s = new Step(name, Thread.currentThread());
		s.generation = generation;
		s.finished = true;
		s.endTime = System.currentTimeMillis();
		s.during = runningWork();
		s.byPoll = fromPoll;
		if (applyTables(s, rmNew, rtNew, imp)) {
			tableTop = s;
			log("'" + name + "' changed " + (s.rmBefore != null ? "ROI Manager " : "") + (s.rtBefore != null ? "Results " : "")
				+ "(undo on " + (imp == null ? id : imp.getTitle()) + ")");
		}
	}

	/**
	 * The ROI Manager / Results now are {@code rmNew} / {@code rtNew} (null: unchanged). The state
	 * before becomes part of {@code step}, kept on image {@code imp}. False if nothing was kept.
	 */
	private boolean applyTables(Step step, Tables.RoiList rmNew, Tables.Results rtNew, ImagePlus imp) {
		int id = imp == null ? 0 : imp.getID();
		Tables.RoiList rmOld = rmKnown;
		Tables.Results rtOld = rtKnown;
		if (rmNew != null) rmKnown = rmNew;
		if (rtNew != null) rtKnown = rtNew;
		// No image (or one closed meanwhile) to undo it from: as without this plugin.
		if (imp == null || imp.getWindow() == null && ij.macro.Interpreter.getBatchModeImage(id) != imp) return false;
		// A step that already holds a state before keeps it (the oldest one): only "now" moves on.
		if (rmNew != null && rmOld != null) {
			if (step.rmBefore == null) {
				step.rmBefore = rmOld;
				totalBytes += rmOld.bytes;
			}
			step.rmSigNow = rmNew.sig;
		}
		if (rtNew != null && rtOld != null) {
			if (step.rtBefore == null) {
				if (rtOld.table == null) {
					if (!tooLargeNoted) notice(id, "the Results table is too large to keep - its changes cannot be undone");
					tooLargeNoted = true;
				} else {
					step.rtBefore = rtOld;
					totalBytes += rtOld.bytes;
				}
			}
			if (step.rtBefore != null) step.rtSigNow = rtNew.sig;
			if (rtNew.table != null) tooLargeNoted = false;
		}
		if (step.rmBefore == null && step.rtBefore == null) return false;
		if (step.origin == 0) step.origin = id;
		if (step.origin != id) return false;
		if (!allSteps.contains(step)) allSteps.add(step);
		Deque<Step> d = undo.get(id);
		if (d == null || !d.contains(step)) { // a recorded step is in the history already
			push(undo, id, step);
			capDepth(id, step);
		}
		clearRedo(id);
		return true;
	}

	/** Undo/redo of the ROI Manager / Results part of a step (only if nothing changed them since). */
	private void restoreTables(Step step, boolean forUndo) {
		if (!step.hasTables()) return;
		tableTop = null; // nothing merges into a step that was undone or redone
		int id = step.origin;
		Map<Integer, Deque<Step>> srcMap = forUndo ? undo : redo, dstMap = forUndo ? redo : undo;
		boolean kept = false;
		Tables.RoiList rmWant = forUndo ? step.rmBefore : step.rmAfter;
		if (rmWant != null) {
			Tables.RoiList now = rmKnown;
			totalBytes -= rmWant.bytes;
			if (forUndo) step.rmBefore = null; else step.rmAfter = null;
			if (now == null || now.sig != step.rmSigNow) {
				notes.add("ROI Manager changed since - left as it is");
			} else {
				if (forUndo) step.rmAfter = now; else step.rmBefore = now;
				totalBytes += now.bytes;
				step.rmSigNow = rmWant.sig;
				rmKnown = rmWant;
				pendingUi.add(() -> Tables.restoreRois(rmWant));
				kept = true;
			}
		}
		Tables.Results rtWant = forUndo ? step.rtBefore : step.rtAfter;
		if (rtWant != null) {
			Tables.Results now = rtKnown;
			totalBytes -= rtWant.bytes;
			if (forUndo) step.rtBefore = null; else step.rtAfter = null;
			if (now == null || now.sig != step.rtSigNow || now.table == null) {
				notes.add("Results changed since - left as they are");
			} else {
				if (forUndo) step.rtAfter = now; else step.rtBefore = now;
				totalBytes += now.bytes;
				step.rtSigNow = rtWant.sig;
				rtKnown = rtWant;
				pendingUi.add(() -> Tables.restoreResults(rtWant));
				kept = true;
			}
		}
		Deque<Step> src = srcMap.get(id);
		if (src != null && src.peek() == step) src.pop();
		if (kept && image(id) != null) push(dstMap, id, step);
	}

	/** After a restore: the list / table as it really came out is the reference (adding ROIs may renumber them). */
	private void syncTablesAfterRestore(Step step) {
		Tables.RoiList rmSeen = rmKnown;
		Tables.Results rtSeen = rtKnown;
		Tables.RoiList rmNew = rmSeen != null && Tables.rmSig() != rmSeen.sig ? Tables.copyRois(rmSeen) : null;
		Tables.Results rtNew = rtSeen != null && Tables.rtSig() != rtSeen.sig ? Tables.copyResults() : null;
		synchronized (this) {
			if (rmNew != null && rmKnown == rmSeen) {
				if (step != null && step.rmSigNow == rmSeen.sig) step.rmSigNow = rmNew.sig;
				rmKnown = rmNew;
			}
			if (rtNew != null && rtKnown == rtSeen) {
				if (step != null && step.rtSigNow == rtSeen.sig) step.rtSigNow = rtNew.sig;
				rtKnown = rtNew;
			}
		}
	}

	// ----------------------------------------------------- brush strokes, closing

	/** Mouse presses on images (before the tool sees them) and windows being closed. */
	private void awtEvent(java.awt.AWTEvent e) {
		if (!enabled) return;
		int id = e.getID();
		if (id == java.awt.event.MouseEvent.MOUSE_PRESSED && e.getSource() instanceof ij.gui.ImageCanvas) {
			java.awt.event.MouseEvent me = (java.awt.event.MouseEvent) e;
			Step open = strokeInProgress();
			if (open != null) stepFinished(open); // a release we did not see
			if (me.isPopupTrigger() || me.getButton() != java.awt.event.MouseEvent.BUTTON1) return;
			String tool = ij.gui.Toolbar.getToolName();
			if (!isPaintTool(tool)) return;
			recordStroke(((ij.gui.ImageCanvas) e.getSource()).getImage(), toolLabel(tool));
		} else if (id == java.awt.event.MouseEvent.MOUSE_RELEASED) {
			Step s = strokeInProgress();
			if (s != null) endStrokeLater(s);
		} else if (id == java.awt.event.WindowEvent.WINDOW_CLOSING && e.getSource() instanceof ij.gui.ImageWindow) {
			prepareClose(((ij.gui.ImageWindow) e.getSource()).getImagePlus());
		}
	}

	private synchronized Step strokeInProgress() {
		return stroke != null && stroke.running() && !stroke.finished ? stroke : null;
	}

	/** Tools that paint into the pixels (ImageJ's and Fiji's pencil, paintbrush, flood fill; spray can, eraser...). */
	static boolean isPaintTool(String name) {
		if (name == null) return false;
		String n = name.toLowerCase(java.util.Locale.ROOT);
		if (n.contains("selection")) return false;
		return n.contains("pencil") || n.contains("paintbrush") || n.contains("flood") || n.contains("spray")
			|| n.contains("eraser") || n.contains("overlay brush") || n.contains("paint");
	}

	private static String toolLabel(String name) {
		String n = name;
		int dash = n.indexOf(" - ");
		if (dash > 0) n = n.substring(0, dash);
		if (n.endsWith(" Tool")) n = n.substring(0, n.length() - 5);
		return n.trim();
	}

	/** Before the first dab of a stroke: the plane it paints on (and selection/overlay) is kept. */
	private synchronized void recordStroke(ImagePlus imp, String label) {
		sweep();
		if (imp == null || image(imp.getID()) == null || imp.getStack().isVirtual() || busy(imp)) return;
		int id = imp.getID();
		Step step = new Step(label, Thread.currentThread());
		step.origin = id;
		step.generation = generation;
		step.lastTouch = System.currentTimeMillis();
		recent.add(step);
		stroke = step;
		DisplayState ls = DisplayState.full(imp);
		if (ls != null) step.lightAtStart.put(id, ls);
		int plane = imp.getCurrentSlice();
		long need = (long) imp.getWidth() * imp.getHeight() * imp.getBytesPerPixel();
		long limit = limitBytes();
		boolean room = heapHasRoom(need, step, true);
		if (room) evict(need, limit, step);
		if (room && totalBytes + need <= limit) {
			try {
				Snapshot snap = Snapshot.ofPlane(imp, plane);
				step.before.put(id, snap);
				totalBytes += snap.bytes;
				snapshotsTaken++;
			} catch (OutOfMemoryError e) {
				notice(id, "out of memory - '" + label + "' cannot be undone");
			}
		} else {
			notice(id, "not enough memory - '" + label + "' cannot be undone");
		}
		if (step.before.isEmpty()) { // no copy: the stroke is left to ImageJ's own undo
			step.finished = true;
			step.endTime = System.currentTimeMillis();
			stroke = null;
			dirty.add(id);
			return;
		}
		allSteps.add(step);
		push(undo, id, step);
		capDepth(id, step);
		clearRedo(id);
		dirty.remove(id);
		log("stroke '" + label + "' on " + imp.getTitle() + " (plane " + plane + ")");
	}

	/** The stroke ends once the image has not changed for a moment (a macro tool may still be drawing). */
	private void endStrokeLater(Step s) {
		s.released = true;
		javax.swing.Timer t = new javax.swing.Timer(STROKE_QUIET_MS, null);
		t.setRepeats(false);
		t.addActionListener(ev -> {
			long quiet;
			synchronized (MultiUndo.this) {
				quiet = System.currentTimeMillis() - s.lastTouch;
			}
			if (s.finished) return;
			if (quiet < STROKE_QUIET_MS) {
				t.setInitialDelay((int) Math.max(50, STROKE_QUIET_MS - quiet));
				t.restart();
			} else {
				finishOffEdt(s);
			}
		});
		t.start();
	}

	/** The user is closing this image: keep its state (without copying the pixels) for Reopen Closed Image. */
	private synchronized void prepareClose(ImagePlus imp) {
		if (!enabled || keepClosed <= 0 || imp == null || imp.getWindow() == null) return;
		if (imp.getStack().isVirtual() || imp.getProperty(ij.gui.Plot.PROPERTY_KEY) != null) return;
		// Larger than the history may hold: keeping it would push out all other history (and still not fit).
		if (Snapshot.estimateBytes(imp) > Math.min(limitBytes(), maxImageMB * 1024L * 1024)) return;
		Closing c = closing.get(imp.getID());
		if (c != null && System.currentTimeMillis() - c.time < 1000) return; // the same close (button and command)
		closing.put(imp.getID(), new Closing(Snapshot.ofClosing(imp), imp.getWindow().getLocation()));
	}

	/** The image the user closed: kept (pixels and history) for Reopen Closed Image. */
	private void keepClosedImage(int id, Closing c) {
		Step s = new Step("Close", Thread.currentThread());
		s.generation = generation;
		s.finished = true;
		s.endTime = System.currentTimeMillis();
		s.location = c.location;
		s.closed.put(id, c.snap);
		s.parked.put(id, new Step.Parked(undo.remove(id), redo.remove(id)));
		totalBytes += c.snap.bytes;
		allSteps.add(s);
		closedImages.add(s);
		while (closedImages.size() > keepClosed) evictStep(closedImages.remove(0), null);
		evict(0, limitBytes(), s);
		log("kept closed image " + id + " (" + mb(c.snap.size) + ")");
		spillLater(c.snap);
		holdTops();
	}

	/** Reopen Closed Image: the newest closed image comes back with its undo history. */
	void reopenClosed() {
		submit(this::reopenLocked, "Reopen Closed Image");
	}

	private Step reopenLocked() {
		sweep();
		closedImages.removeIf(s -> s.closed.isEmpty() || !allSteps.contains(s));
		if (closedImages.isEmpty()) {
			IJ.showStatus("Multi-Undo: no closed image to reopen");
			return HANDLED;
		}
		Step s = closedImages.remove(closedImages.size() - 1);
		if (!pin(s, true)) {
			boolean lost = false;
			for (Snapshot x : s.closed.values()) lost |= x.readFailed || !x.alive();
			if (lost) evictStep(s, null);
			else closedImages.add(s); // only short of memory now: try again later
			return releasedMessage();
		}
		Map.Entry<Integer, Snapshot> e = s.closed.entrySet().iterator().next();
		int oldId = e.getKey();
		ImagePlus n = e.getValue().recreate();
		totalBytes -= e.getValue().bytes;
		s.closed.clear();
		Step.Parked p = s.parked.remove(oldId);
		if (p != null) {
			adopt(p.undo, undo, oldId, n.getID());
			adopt(p.redo, redo, oldId, n.getID());
		}
		dropAll(s);
		showImage(n);
		final java.awt.Point loc = s.location;
		if (loc != null) pendingUi.add(() -> {
			java.awt.Window w = n.getWindow();
			if (w != null) w.setLocation(loc);
		});
		rememberState(n);
		Step done = new Step("\"" + n.getTitle() + "\"", null);
		log("reopened " + n.getTitle());
		return done;
	}

	// ---------------------------------------------------------------- the disk

	private long diskLimit() {
		return (long) (diskGB * (1L << 30));
	}

	private boolean diskHasRoom(long size) {
		if (diskGB <= 0) return false;
		if (DiskStore.used() + size > diskLimit()) return false;
		long free = DiskStore.usable();
		return free < 0 || free - size > MIN_FREE_DISK;
	}

	/** Moves one snapshot's pixels to disk now (under the lock). */
	private boolean spillNow(Snapshot s) {
		ImageStack st = s.memoryStack();
		if (st == null || s.onDisk() || s.bytes == 0 || !diskHasRoom(s.size)) return false;
		try {
			DiskStore.Stored d = DiskStore.write(st);
			if (s.attachDisk(d)) {
				totalBytes -= s.bytes;
				s.bytes = 0;
				spilled++;
				return true;
			}
		} catch (Exception e) {
			error("cannot write undo data to " + DiskStore.root() + ": " + e);
			diskGB = 0; // do not try again in this session
		}
		return false;
	}

	/** Moves a snapshot to disk in the background (closed images: no wait for the user). */
	private void spillLater(Snapshot s) {
		if (diskGB <= 0 || !diskHasRoom(s.size)) return;
		s.spillQueued = true; // held in memory until written (holdTops)
		try {
			diskWriter.submit(() -> {
				try {
					spillTask(s);
				} finally {
					synchronized (MultiUndo.this) {
						s.spillQueued = false;
						holdTops();
					}
				}
			});
		} catch (java.util.concurrent.RejectedExecutionException e) {
			s.spillQueued = false;
		}
	}

	private void spillTask(Snapshot s) {
		ImageStack st;
		synchronized (MultiUndo.this) {
			if (s.onDisk() || s.bytes == 0 || !diskHasRoom(s.size)) return;
			st = s.memoryStack();
		}
		if (st == null) return;
		try {
			DiskStore.Stored d = DiskStore.write(st);
			synchronized (MultiUndo.this) {
				if (s.attachDisk(d)) {
					totalBytes -= s.bytes;
					s.bytes = 0;
					spilled++;
					holdTops();
				}
			}
		} catch (Exception e) {
			error("cannot write undo data to " + DiskStore.root() + ": " + e);
			diskGB = 0; // do not try again in this session
		}
	}

	/** Test hook: the display base as if the image had been opened outside a macro. */
	synchronized void rememberDisplayForTest(ImagePlus imp) {
		rememberDisplay(imp);
	}

	/** Snapshots moved to disk so far (for tests). */
	volatile int spilled;

	/** Moves the oldest snapshots in memory to disk (never those of {@code keep} or of a running step). */
	private boolean spillOldest(Step keep) {
		if (diskGB <= 0) return false;
		for (int pass = 0; pass < 2; pass++) { // the newest snapshot of each image only if nothing else is left
			for (Step st : allSteps) {
				if (st == keep || st.running()) continue;
				for (Map<Integer, Snapshot> m : Arrays.asList(st.before, st.after, st.createdAfter, st.closed))
					for (Snapshot s : m.values())
						if (s.bytes > 0 && (pass == 1 || !heldTops.contains(s)) && spillNow(s)) return true;
			}
		}
		return false;
	}

	// ------------------------------------------------------------- undo / redo

	/** Top of an image's stack, skipping steps that lost this image (eviction). */
	private static Step top(Deque<Step> d, int id, boolean forUndo) {
		if (d == null) return null;
		while (!d.isEmpty()) {
			Step s = d.peek();
			if (forUndo ? s.undoableFrom(id) : s.redoableFrom(id)) return s;
			d.pop();
		}
		return null;
	}

	/** Images whose newest step is not {@code step} would lose later work. */
	private String blockedBy(Step step, List<Integer> ids, Map<Integer, Deque<Step>> stacks) {
		for (int id : ids) {
			ImagePlus imp = image(id);
			Deque<Step> d = stacks.get(id);
			if (imp != null && (d == null || d.peek() != step)) return imp.getTitle();
		}
		return null;
	}

	/**
	 * Called for the "Undo" command, inside Executer's listener lock: decides only
	 * whether this history answers it; the restore itself runs on the restore thread.
	 * @return true if handled here, false to let ImageJ's own Undo run.
	 */
	boolean undo() {
		ImagePlus imp = WindowManager.getCurrentImage();
		if (!handlesUndo(imp)) return false;
		submit(() -> undoLocked(imp), "Undo");
		return true;
	}

	private static boolean onMacroThread() {
		return Thread.currentThread().getName().startsWith("Run$_") || ij.macro.Interpreter.isBatchMode();
	}

	/** Redo (our own command, not under any ImageJ lock); waits until it is done. */
	boolean redo() {
		pollTables();
		ImagePlus imp = WindowManager.getCurrentImage();
		submit(() -> redoLocked(imp), "Redo");
		return true;
	}

	/** Locked by a command that is still running on another thread (a lock left by a finished thread does not count). */
	private synchronized boolean busy(ImagePlus imp) {
		if (!imp.isLockedByAnotherThread()) return false;
		Thread me = Thread.currentThread();
		for (Step s : recent) if (s.running() && s.thread != me && s.thread.isAlive()) return true;
		return false;
	}

	private synchronized boolean handlesUndo(ImagePlus imp) {
		sweep();
		if (imp == null) return false;
		if (restoresPending > 0) return true; // decided after the queued undo/redo, on the restore thread
		Thread th = Thread.currentThread();
		// run("Undo") inside a macro that we are still recording: keep ImageJ semantics.
		Step cur = current.get(th);
		if (cur != null && cur.running() && IJ.macroRunning()) return false;
		int id = imp.getID();
		// The newest step of this image has not ended (a dialog, a waiting macro, the Threshold window's
		// thread): Cmd+Z behaves as without this plugin.
		Deque<Step> du = undo.get(id);
		// Its thread is already done (Cmd+Z right after the command, before the watcher noticed): end it now.
		if (du != null && du.peek() != null && du.peek().running() && !du.peek().marker
			&& du.peek().thread != Thread.currentThread() && !EventQueue.isDispatchThread()
			&& (du.peek().released || !du.peek().thread.isAlive() || idleInPool(du.peek().thread))) {
			stepFinished(du.peek());
			du = undo.get(id);
		}
		if (du != null && du.peek() != null && du.peek().running()) {
			log("undo on " + imp.getTitle() + ": '" + du.peek().command + "' still running -> ImageJ undo");
			return false;
		}
		if (dirty.remove(id)) {
			Long h = stateHash.get(id);
			if (h == null || imp.getSizeInBytes() > MAX_HASH_BYTES || h != checksum(imp)) {
				log("undo on " + imp.getTitle() + ": interactive change -> ImageJ undo");
				return false;
			}
			log("undo on " + imp.getTitle() + ": only display updates since last step");
		}
		return top(undo.get(id), id, true) != null;
	}

	/**
	 * Queues an undo/redo. A macro (or our Redo command) waits for it, so that
	 * its next command sees the restored image; a menu Undo does not wait.
	 */
	private void submit(Action a, String verb) {
		synchronized (this) {
			restoresPending++;
		}
		java.util.concurrent.Future<?> f = restorer.submit(() -> {
			try {
				runThenUi(a, verb);
			} catch (Throwable e) {
				error("error in " + verb + ": " + e);
				if (debug) IJ.handleException(e);
			} finally {
				synchronized (MultiUndo.this) {
					restoresPending--;
				}
			}
		});
		if (verb.equals("Redo") || IJ.macroRunning()) waitForRestores(f);
	}

	private synchronized int pending() { return restoresPending; }

	/**
	 * Waits for a queued undo/redo ({@code f}, or all of them). Never on the event
	 * thread, and not while the event thread waits for Executer's listener lock,
	 * which our caller may hold: the restore needs the event thread (deadlock).
	 */
	private void waitForRestores(java.util.concurrent.Future<?> f) {
		if (EventQueue.isDispatchThread() || Thread.currentThread().getName().equals("Multi-Undo restore")) return;
		long end = System.currentTimeMillis() + 120_000;
		while (f != null ? !f.isDone() : pending() > 0) {
			if (System.currentTimeMillis() > end || edtWaitsForExecuter()) {
				log("not waiting for the undo/redo to finish");
				return;
			}
			try {
				if (f != null) f.get(20, java.util.concurrent.TimeUnit.MILLISECONDS);
				else Thread.sleep(20);
			} catch (java.util.concurrent.TimeoutException ignored) {
				// poll again
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				return;
			} catch (Exception e) {
				return;
			}
		}
	}

	private boolean edtWaitsForExecuter() {
		Thread t = edtThread;
		if (t == null || t.getState() != Thread.State.BLOCKED) return false;
		for (StackTraceElement e : t.getStackTrace())
			if (e.getClassName().equals("ij.Executer")) return true;
		return false;
	}

	private interface Action { Step run(); }

	/** Sentinel: handled, nothing done (a message is already in the status bar). */
	private static final Step HANDLED = new Step("", null);

	/**
	 * Runs the bookkeeping under the lock, then changes the images and windows
	 * without it: replacing, showing or closing a window waits for the event
	 * thread, whose image events need the lock.
	 */
	private void runThenUi(Action a, String verb) {
		Step step;
		List<Runnable> ui;
		synchronized (this) {
			restoreEnd = Long.MAX_VALUE;
			try {
				step = a.run();
			} catch (Throwable e) {
				// e.g. out of memory for a snapshot: forget the half-done work, keep detection running
				pendingUi.clear();
				restored.clear();
				notes.clear();
				restoreEnd = System.currentTimeMillis();
				IJ.showStatus("Multi-Undo: " + verb + " failed: " + e);
				throw e;
			}
			ui = new ArrayList<>(pendingUi);
			pendingUi.clear();
			holdTops();
		}
		try {
			for (Runnable r : ui) {
				try {
					r.run();
				} catch (Throwable e) { // one failing window must not stop the others
					error("error in " + verb + ": " + e);
				}
			}
		} finally {
			try {
				if (step != null && step != HANDLED && step.hasTables()) syncTablesAfterRestore(step);
			} catch (Throwable e) {
				error("cannot read ROI Manager / Results: " + e);
			}
			synchronized (this) {
				for (ImagePlus imp : restored) {
					if (imp.isProcessor()) Procs.get(imp); // a restore is a command boundary too
					rememberState(imp);
				}
				restored.clear();
				restoreEnd = System.currentTimeMillis();
			}
		}
		String note;
		synchronized (this) {
			note = notes.isEmpty() ? "" : " - " + String.join("; ", notes);
			notes.clear();
		}
		if (step == null || step == HANDLED) return;
		ImagePlus cur0 = WindowManager.getCurrentImage();
		if (cur0 != null) Undo.setup(Undo.NOTHING, cur0); // reset() alone keeps compound-filter and overlay states
		Undo.reset();
		ContrastAdjuster.update(); // let an open B&C window show the restored range
		ImagePlus now = WindowManager.getCurrentImage();
		if (now != null) {
			int id = now.getID();
			IJ.showStatus(verb + ": " + step.command + "   (" + undoCount(id) + " undo, " + redoCount(id) + " redo left for \""
				+ now.getTitle() + "\")" + note);
		} else if (!note.isEmpty()) {
			IJ.showStatus(verb + ": " + step.command + note);
		}
		if (!note.isEmpty()) log(verb + note);
	}

	/** Warnings of the running undo/redo, shown with its final status message. */
	private final List<String> notes = new ArrayList<>();

	/** Images restored in place by the running undo/redo; their checksum is taken afterwards. */
	private final List<ImagePlus> restored = new ArrayList<>();

	private Step undoLocked(ImagePlus imp) {
		sweep();
		if (imp == null || image(imp.getID()) == null) return HANDLED;
		int id = imp.getID();
		Step step = top(undo.get(id), id, true);
		if (step == null) {
			IJ.showStatus("Multi-Undo: nothing to undo for \"" + imp.getTitle() + "\"");
			return HANDLED;
		}
		if (step.running()) {
			IJ.showStatus("Multi-Undo: '" + step.command + "' is still running");
			return HANDLED;
		}
		if (busy(imp)) {
			IJ.showStatus("Multi-Undo: \"" + imp.getTitle() + "\" is busy (a command is still working on it)");
			return HANDLED;
		}
		// Undoing the creation of this window would also drop its redo steps: not without asking.
		if (step.created.contains(id) && redo.get(id) != null && !redo.get(id).isEmpty()) {
			notice(id, "\"" + imp.getTitle() + "\" was created by '" + step.command
				+ "' - redo its steps or close it yourself");
			return HANDLED;
		}
		String blocker = blockedBy(step, step.created, undo);
		if (blocker != null) {
			IJ.showStatus("Multi-Undo: undo the later changes of \"" + blocker + "\" first (it was created by '"
				+ step.command + "')");
			return HANDLED;
		}
		log("undo '" + step.command + "' from " + imp.getTitle());
		if (!pin(step, true)) return releasedMessage();
		applyUndo(step);
		return step;
	}

	private Step redoLocked(ImagePlus imp) {
		sweep();
		if (imp == null || image(imp.getID()) == null) return HANDLED;
		if (busy(imp)) {
			IJ.showStatus("Multi-Undo: \"" + imp.getTitle() + "\" is busy (a command is still working on it)");
			return HANDLED;
		}
		int id = imp.getID();
		Step step = top(redo.get(id), id, false);
		if (step == null) {
			IJ.showStatus("Multi-Undo: nothing to redo for \"" + imp.getTitle() + "\"");
			return HANDLED;
		}
		String blocker = blockedBy(step, step.reopened, redo);
		if (blocker != null) {
			IJ.showStatus("Multi-Undo: \"" + blocker + "\" was changed since - cannot redo '" + step.command + "'");
			return HANDLED;
		}
		log("redo '" + step.command + "' from " + imp.getTitle());
		dirty.remove(id);
		if (!pin(step, false)) return releasedMessage();
		applyRedo(step);
		return step;
	}

	/** Restores the images to before the step: in place, closes what it created, re-opens what it closed. */
	private void applyUndo(Step step) {
		Set<Integer> pixelIds = new HashSet<>(step.before.keySet());
		restoreInPlace(step, step.before, step.after, undo, redo);
		// The snapshot may have been taken after a light command of the same macro: back to the start state.
		for (int id : pixelIds) {
			DisplayState ls = step.lightAtStart.get(id);
			ImagePlus t = image(id);
			if (ls != null && t != null && step.after.containsKey(id) && ls.fits(t)) pendingUi.add(() -> ls.applyTo(t));
		}
		restoreDisplay(step, step.displayBefore, step.displayAfter, undo, redo);
		// Redo needs an image to start from: the command's image (if it stays open) or one restored/re-opened here.
		boolean redoable = (!step.created.contains(step.origin) && image(step.origin) != null)
			|| !step.after.isEmpty() || !step.closed.isEmpty();
		for (int id : new ArrayList<>(step.created)) {
			ImagePlus t = image(id);
			if (t != null) {
				// A long step (a macro waiting for the user, a slow script) may have picked up a window the user
				// opened meanwhile; plots come back only as pictures: such windows are never closed by Undo.
				if (step.endTime - step.startTime > LONG_STEP_MS || t.getProperty(ij.gui.Plot.PROPERTY_KEY) != null) {
					notes.add("\"" + t.getTitle() + "\" left open");
					undo.remove(id);
					continue;
				}
				Snapshot a = redoable ? snapshotForRestore(t, step) : null;
				if (a != null) {
					step.createdAfter.put(id, a);
					totalBytes += a.bytes;
					closeImage(t);
				} else if (t.getStack().isVirtual()) {
					closeImage(t); // its data stays on disk
				} else {
					// No way back: never close a window without it (the user closes it, with ImageJ's prompt).
					notes.add("\"" + t.getTitle() + "\" left open (it could not be brought back)");
				}
			}
			undo.remove(id);
			clearRedo(id);
		}
		step.created.clear();
		for (Map.Entry<Integer, Snapshot> e : new ArrayList<>(step.closed.entrySet())) {
			int oldId = e.getKey();
			ImagePlus n = e.getValue().recreate();
			totalBytes -= e.getValue().bytes;
			step.closed.remove(oldId);
			int newId = n.getID();
			Step.Parked p = step.parked.remove(oldId);
			if (p != null) {
				adopt(p.undo, undo, oldId, newId);
				adopt(p.redo, redo, oldId, newId);
			}
			step.reopened.add(newId);
			push(redo, newId, step);
			showImage(n);
			rememberState(n);
		}
		restoreTables(step, true);
		// Redo of created images (Duplicate, Z Project, ...) is offered on the image the command ran on.
		if (!step.createdAfter.isEmpty() && image(step.origin) != null)
			push(redo, step.origin, step);
		if (step.isEmpty()) allSteps.remove(step);
		evict(0, limitBytes(), step);
	}

	/** Redoes the step: in place, closes what undo re-opened, re-creates what the step had created. */
	private void applyRedo(Step step) {
		restoreInPlace(step, step.after, step.before, redo, undo);
		restoreDisplay(step, step.displayAfter, step.displayBefore, redo, undo);
		restoreTables(step, false);
		Deque<Step> o = redo.get(step.origin);
		if (o != null) o.remove(step);
		for (int id : new ArrayList<>(step.reopened)) {
			ImagePlus t = image(id);
			Deque<Step> r = redo.remove(id);
			if (r != null) r.remove(step);
			if (t == null) continue;
			Snapshot b = snapshotForRestore(t, step);
			if (b == null) { // keep the re-opened image open rather than lose it
				if (r != null) redo.put(id, r);
				notes.add("not enough memory: \"" + t.getTitle() + "\" stays open");
				continue;
			}
			step.closed.put(id, b);
			totalBytes += b.bytes;
			step.parked.put(id, new Step.Parked(undo.remove(id), r));
			closeImage(t);
		}
		step.reopened.clear();
		for (Map.Entry<Integer, Snapshot> e : new ArrayList<>(step.createdAfter.entrySet())) {
			ImagePlus n = e.getValue().recreate();
			totalBytes -= e.getValue().bytes;
			step.createdAfter.remove(e.getKey());
			step.created.add(n.getID());
			push(undo, n.getID(), step);
			showImage(n);
			rememberState(n);
		}
		if (step.isEmpty()) allSteps.remove(step);
		evict(0, limitBytes(), step);
	}

	/** Holds the snapshots an undo (or redo) of {@code step} will use; false if one was released. */
	private boolean pin(Step step, boolean forUndo) {
		pinProblem = null;
		List<Snapshot> all = new ArrayList<>((forUndo ? step.before : step.after).values());
		all.addAll((forUndo ? step.closed : step.createdAfter).values());
		long need = 0;
		for (Snapshot s : all) if (s.needsRead()) need += s.size;
		if (need > 0 && !heapHasRoom(need, step, true)) {
			pinProblem = "not enough free memory to read this step back from disk";
			return false;
		}
		boolean ok = true;
		for (Snapshot s : all) ok &= s.pin();
		if (!ok) {
			for (Snapshot s : all) {
				s.unpin();
				if (s.readFailed) pinProblem = "this step could not be read back from disk - it was dropped";
				else if (pinProblem == null && s.alive() && s.onDisk()) pinProblem = "not enough free memory to read this step back from disk";
			}
			if (pinProblem != null) error(pinProblem + " ('" + step.command + "')");
		}
		return ok;
	}

	private String pinProblem;

	private Step releasedMessage() {
		sweep();
		String p = pinProblem;
		pinProblem = null;
		IJ.showStatus("Multi-Undo: " + (p != null ? p : "this part of the history was released to free memory"));
		return HANDLED;
	}

	private long lastGc;

	/**
	 * True if a copy of {@code need} bytes leaves a reserve of free heap (5%, at least
	 * 128 MB) for ImageJ and other plugins. Used memory includes garbage, so before
	 * saying no it lets the GC run (at most every 10 s).
	 */
	private boolean heapHasRoom(long need, Step keep, boolean mayDropHistory) {
		long reserve = reserveBytes();
		if (need <= availableHeap() - reserve) return true;
		// "Used" includes garbage: collect first (at most every 10 s), before giving up any history.
		long now = System.currentTimeMillis();
		if (testAvailable < 0 && now - lastGc >= 10_000) {
			lastGc = now;
			System.gc();
			if (mayDropHistory) sweep();
			if (need <= availableHeap() - reserve) return true;
		}
		// Then our own history: if dropping our oldest steps covers the deficit, do that
		// (their memory is free for the next collection, which the JVM runs before running out).
		long deficit = need - (availableHeap() - reserve);
		if (deficit <= totalBytes - (keep == null ? 0 : keep.bytes())) {
			evict(0, totalBytes - deficit, keep);
			return testAvailable < 0 || need <= availableHeap() - reserve;
		}
		return false;
	}

	/** Free heap left for ImageJ and other plugins after any snapshot: 5 %, at least 128 MB. */
	static long reserveBytes() {
		return Math.max(128L << 20, Runtime.getRuntime().maxMemory() / 20);
	}

	/** Test hook: heap available to the plugin minus its history; -1 = real heap. */
	static volatile long testAvailable = -1;

	private long availableHeap() {
		if (testAvailable >= 0) return testAvailable - totalBytes;
		Runtime rt = Runtime.getRuntime();
		return rt.maxMemory() - (rt.totalMemory() - rt.freeMemory());
	}

	/**
	 * Snapshot taken during undo/redo (for the way back). Null if it does not fit
	 * under the limit even after evicting older steps, if memory runs out, or for a
	 * virtual stack (never loaded into memory): that image then has no way back.
	 */
	private Snapshot snapshotForRestore(ImagePlus imp, Step keep) {
		return snapshotForRestore(imp, keep, null);
	}

	/** Like {@code like} (the same plane of a brush stroke, else the whole stack). */
	private Snapshot snapshotForRestore(ImagePlus imp, Step keep, Snapshot like) {
		if (imp.getStack().isVirtual()) {
			log("no snapshot of virtual stack " + imp.getTitle());
			return null;
		}
		long need = like != null && like.plane > 0 ? like.size : Snapshot.estimateBytes(imp);
		long limit = limitBytes();
		evict(need, limit, keep);
		if (totalBytes + need > limit) {
			log("no room for snapshot of " + imp.getTitle());
			return null;
		}
		if (!heapHasRoom(need, keep, false)) {
			log("not enough free heap for snapshot of " + imp.getTitle());
			return null;
		}
		try {
			return Snapshot.like(like, imp);
		} catch (OutOfMemoryError e) {
			log("out of memory for snapshot of " + imp.getTitle());
			return null;
		}
	}

	/** Gives the parked history of a closed image to its re-opened successor. */
	private static void adopt(Deque<Step> d, Map<Integer, Deque<Step>> stacks, int oldId, int newId) {
		if (d == null || d.isEmpty()) return;
		for (Step s : d) s.rekey(oldId, newId);
		stacks.put(newId, d);
	}

	/** Queued: runs after the lock is released (see runThenUi). */
	private void showImage(ImagePlus imp) {
		openingByUs.add(imp.getID());
		pendingUi.add(imp::show);
	}

	/** Queued: runs after the lock is released (see runThenUi). */
	private void closeImage(ImagePlus imp) {
		int id = imp.getID();
		closingByUs.add(id);
		stateHash.remove(id);
		dirty.remove(id);
		pendingUi.add(() -> {
			imp.changes = false;
			imp.close();
		});
	}

	/**
	 * Restores {@code from} into the images, saving their current state into
	 * {@code to}; moves the step from stack {@code src} to stack {@code dst}.
	 * Images for which this step is no longer the newest entry are left alone.
	 */
	private void restoreInPlace(Step step, Map<Integer, Snapshot> from, Map<Integer, Snapshot> to,
		Map<Integer, Deque<Step>> src, Map<Integer, Deque<Step>> dst)
	{
		for (Map.Entry<Integer, Snapshot> e : new ArrayList<>(from.entrySet())) {
			int imgId = e.getKey();
			Deque<Step> s = src.get(imgId);
			ImagePlus target = image(imgId);
			if (target == null || s == null || s.peek() != step) {
				totalBytes -= e.getValue().bytes;
				e.getValue().discard();
				from.remove(imgId);
				if (s != null) s.remove(step);
				continue;
			}
			s.pop();
			Snapshot wanted = e.getValue();
			from.remove(imgId);
			totalBytes -= wanted.bytes; // freed before the new snapshot is taken
			Snapshot now = snapshotForRestore(target, step, wanted);
			pendingUi.add(() -> wanted.restoreInto(target)); // may replace the window: not under the lock
			restored.add(target);
			if (now != null) {
				to.put(imgId, now);
				totalBytes += now.bytes;
				push(dst, imgId, step);
			} else {
				notes.add("not enough memory to keep the way back for \"" + target.getTitle() + "\"");
			}
		}
	}

	// ---------------------------------------------------------- ImageListener

	// An exception here would also stop ImageJ from notifying the other plugins' listeners.

	@Override
	public void imageOpened(ImagePlus imp) {
		edtThread = Thread.currentThread();
		if (!enabled) return;
		try {
			opened(imp);
		} catch (Throwable e) {
			error("error in imageOpened: " + e);
		}
	}

	@Override
	public void imageClosed(ImagePlus imp) {
		if (!enabled) return;
		try {
			closed(imp);
		} catch (Throwable e) {
			error("error in imageClosed: " + e);
		}
	}

	@Override
	public void imageUpdated(ImagePlus imp) {
		edtThread = Thread.currentThread();
		if (!enabled) return;
		try {
			updated(imp);
		} catch (Throwable e) {
			error("error in imageUpdated: " + e);
		}
	}

	private synchronized void opened(ImagePlus imp) {
		openingByUs.remove(imp.getID()); // attribution happens at the step's end (trackOpenedAndClosed)
		openedBy.put(imp.getID(), ij.macro.Interpreter.getInstance());
		rememberDisplay(imp);
	}

	private synchronized void closed(ImagePlus imp) {
		int id = imp.getID();
		openedBy.remove(id);
		if (closingByUs.remove(id)) {
			noticeById.remove(id);
			ambiguousOpen.remove(id);
			return;
		}
		stateHash.remove(id);
		dirty.remove(id);
		lastSlice.remove(id);
		ambiguousOpen.remove(id);
		noticeById.remove(id);
		displayBase.remove(id);
		// Closed by a recorded step (e.g. Split Channels): its end keeps snapshot and history.
		Closing c = closing.remove(id); // first: it holds all pixel arrays of the image
		if (pendingFor(id)) return;
		if (c != null && System.currentTimeMillis() - c.time < 120_000) {
			keepClosedImage(id, c);
			return;
		}
		discardImage(id);
	}

	/**
	 * Not registered yet (still being set up by its creator, e.g. a CompositeImage whose title is set before
	 * show()): reading its display would run ImageJ's lazy LUT setup concurrently with the creator.
	 */
	private static boolean underConstruction(ImagePlus imp) {
		// No WindowManager lookup here (its lock is held while Quit asks "Save changes?", which needs this thread).
		// ImageWindow registers the image and sets imp.getWindow() right after the LUT setup.
		return imp.getWindow() == null && ij.macro.Interpreter.getBatchModeImage(imp.getID()) != imp;
	}

	private void updated(ImagePlus imp) {
		if (imp == null || underConstruction(imp)) return;
		long now = System.currentTimeMillis();
		boolean restoring = restoreEnd == Long.MAX_VALUE || now - restoreEnd < GRACE_MS;
		synchronized (this) {
			int id = imp.getID();
			Integer prevSlice = lastSlice.put(id, imp.getCurrentSlice());
			if (restoring) {
				DisplayState d = DisplayState.of(imp);
				if (d != null) displayBase.put(id, d);
				return;
			}
			recent.removeIf(s -> !s.running() && now - s.endTime >= GRACE_MS);
			Closing cl = closing.get(id);
			if (cl != null && now - cl.time > 1000) closing.remove(id); // the close was cancelled: still open, changing
			for (Step s : recent) {
				if (!s.marker && (s.before.containsKey(id) || s.after.containsKey(id) || s.created.contains(id)
					|| s.lightAtStart.containsKey(id) || (s.displayBefore.containsKey(id) && !"Brightness/Contrast".equals(s.command)))) {
					if (s == stroke) s.lastTouch = now;
					// The command's own display changes. While it runs, its end reads them (reading the processor now
					// could disturb a macro drawing with it, see Procs).
					if (!s.running()) {
						DisplayState d = DisplayState.of(imp);
						if (d != null) displayBase.put(id, d);
					}
					return;
				}
			}
			DisplayState ds = DisplayState.of(imp);
			// Display changed without a command (Brightness/Contrast window, ...): an undo step of its own.
			// If the pixels changed too (B&C "Apply"), it is a pixel edit: ImageJ's undo holds it.
			DisplayState base = displayBase.get(id);
			if (ds != null) displayBase.put(id, ds);
			boolean pixelEdit = ds != null && ds.pixelsChangedSince(base);
			if (!pixelEdit && ds != null && base != null && !ds.sameAs(base)) {
				recordDisplay(imp, base, now);
				return;
			}
			// No checksum for this image (too large): a plane that did not change is no edit either.
			if (!stateHash.containsKey(id) && ds != null && ds.samePlaneAs(base)) return;
			// ImageJ's own Undo changes pixels too, but is not a new user edit: the next Cmd+Z continues in our history.
			for (Step s : recent) if (s.marker && (!pixelEdit || "Undo".equals(s.command))) return;
			// Only the slice changed (scrolling a stack): no edit.
			if (prevSlice != null && prevSlice != imp.getCurrentSlice()) return;
			if (undo.containsKey(id) && dirty.add(id))
				log("interactive change on " + imp.getTitle());
		}
	}

	/** Records a display change; changes in quick succession (one slider drag) are merged. */
	private void recordDisplay(ImagePlus imp, DisplayState before, long now) {
		int id = imp.getID();
		Deque<Step> d = undo.get(id);
		Step top = d == null ? null : d.peek();
		if (top != null && "Brightness/Contrast".equals(top.command) && top.displayBefore.containsKey(id) && top.before.isEmpty()
			&& now - top.lastTouch < DISPLAY_MERGE_MS)
		{
			top.lastTouch = now;
			return;
		}
		Step s = new Step("Brightness/Contrast", Thread.currentThread());
		s.endTime = now;
		s.lastTouch = now;
		s.displayBefore.put(id, before);
		allSteps.add(s);
		push(undo, id, s);
		capDepth(id, s);
		clearRedo(id);
		// On the event thread, maybe while a macro draws with this image's processor: keep its drawing state.
		// (only getStack() inside: the checksum itself must not hold that window open)
		if (!stateHash.containsKey(id)) {
			final ImageStack[] st = new ImageStack[1];
			if (Procs.keeping(imp, () -> st[0] = imp.getStack()) && st[0] != null) rememberHash(imp, st[0]);
		}
		log("display change on " + imp.getTitle() + " (undo " + undoCount(id) + ")");
	}

	private void rememberDisplay(ImagePlus imp) {
		if (imp == null || underConstruction(imp)) return;
		DisplayState ds = DisplayState.of(imp);
		if (ds != null) displayBase.put(imp.getID(), ds);
		else displayBase.remove(imp.getID());
	}

	/** Restores display states; like restoreInPlace, but the drawing is queued for after the lock. */
	private void restoreDisplay(Step step, Map<Integer, DisplayState> from, Map<Integer, DisplayState> to,
		Map<Integer, Deque<Step>> src, Map<Integer, Deque<Step>> dst)
	{
		for (Map.Entry<Integer, DisplayState> e : new ArrayList<>(from.entrySet())) {
			int id = e.getKey();
			Deque<Step> s = src.get(id);
			ImagePlus target = image(id);
			from.remove(id);
			if (target == null || s == null || s.peek() != step || !e.getValue().fits(target)) {
				if (s != null) s.remove(step);
				continue;
			}
			s.pop();
			DisplayState wanted = e.getValue();
			DisplayState now = wanted.hasMeta ? DisplayState.full(target) : DisplayState.of(target);
			if (now != null) to.put(id, now);
			if (wanted.hasDisplay) displayBase.put(id, wanted);
			pendingUi.add(() -> wanted.applyTo(target));
			push(dst, id, step);
		}
	}

	// ------------------------------------------------------------- bookkeeping

	private static void push(Map<Integer, Deque<Step>> m, int id, Step step) {
		Deque<Step> d = m.computeIfAbsent(id, k -> new ArrayDeque<>());
		if (d.peek() != step) d.push(step);
	}

	/** Steps kept per image at most; selection, overlay and B&C steps count no bytes, so they are bounded here. */
	static int maxDepth = 200;

	/** Drops the oldest steps of an image beyond maxDepth (bottom of the stack: the order stays consistent). */
	private void capDepth(int id, Step keep) {
		Deque<Step> d = undo.get(id);
		while (d != null && d.size() > maxDepth) {
			Step oldest = d.peekLast();
			if (oldest == keep) break;
			evictStep(oldest, keep);
			if (d.peekLast() == oldest) d.removeLast();
			log("depth limit: dropped '" + oldest.command + "'");
		}
	}

	private void clearRedo(int id) {
		Deque<Step> d = redo.remove(id);
		if (d == null) return;
		for (Step s : d) dropSnapshots(s, id);
	}

	/** Removes every snapshot of one image (on close, or when a step could not be recorded). */
	private void discardImage(int id) {
		Deque<Step> u = undo.remove(id);
		if (u != null) for (Step s : u) dropSnapshots(s, id);
		clearRedo(id);
	}

	private void dropSnapshots(Step s, int id) {
		Snapshot a = s.before.remove(id);
		Snapshot b = s.after.remove(id);
		if (a != null) { heldTops.remove(a); totalBytes -= a.bytes; a.discard(); }
		if (b != null) { totalBytes -= b.bytes; b.discard(); }
		s.created.remove((Integer) id);
		s.reopened.remove((Integer) id);
		s.displayBefore.remove(id);
		s.displayAfter.remove(id);
		s.lightAtStart.remove(id);
		if (s.origin == id) { // the images it created can no longer be redone from here
			for (Snapshot c : s.createdAfter.values()) { totalBytes -= c.bytes; c.discard(); }
			long t = s.bytes();
			s.rmBefore = s.rmAfter = null;
			s.rtBefore = s.rtAfter = null;
			totalBytes -= t - s.bytes();
			s.createdAfter.clear();
		}
		if (s.isEmpty()) allSteps.remove(s);
	}

	/** Drops the oldest steps until {@code need} more bytes fit, never touching {@code keep}. */
	private void evict(long need, long limit, Step keep) {
		while (totalBytes + need > limit) {
			if (spillOldest(keep)) continue; // to disk first, dropped only when the disk is full or off
			Step oldest = null;
			for (Step s : allSteps) if (s != keep) { oldest = s; break; }
			if (oldest == null) return;
			evictStep(oldest, keep);
			log("evicted '" + oldest.command + "' (total " + mb(totalBytes) + ")");
		}
	}

	private static Set<Integer> idsOf(Step s) {
		Set<Integer> ids = new LinkedHashSet<>(s.before.keySet());
		ids.addAll(s.after.keySet());
		ids.addAll(s.created);
		ids.addAll(s.reopened);
		ids.addAll(s.displayBefore.keySet());
		ids.addAll(s.displayAfter.keySet());
		ids.addAll(s.lightAtStart.keySet());
		if (s.hasTables()) ids.add(s.origin);
		if (!s.createdAfter.isEmpty()) ids.add(s.origin);
		return ids;
	}

	/** Removes a step from every stack and frees its snapshots. */
	private void evictStep(Step step, Step keep) {
		if (step.running()) { // still recording: it must not go on as a half step
			step.overflow = true;
			step.openAtStart = null;
		}
		for (int id : idsOf(step)) {
			Deque<Step> u = undo.get(id);
			if (u != null) u.remove(step);
			Deque<Step> r = redo.get(id);
			if (r != null) r.remove(step);
		}
		// Images it had closed cannot come back; steps in their parked history die with them.
		for (Step.Parked p : step.parked.values()) {
			if (p.undo != null) for (Step s : p.undo) if (s != step && s != keep) dropAll(s);
			if (p.redo != null) for (Step s : p.redo) if (s != step && s != keep) dropAll(s);
		}
		dropAll(step);
	}

	// ------------------------------------------------- memory released by the GC

	private static boolean hasReleased(Step s) {
		for (Snapshot x : s.before.values()) if (!x.alive()) return true;
		for (Snapshot x : s.after.values()) if (!x.alive()) return true;
		for (Snapshot x : s.createdAfter.values()) if (!x.alive()) return true;
		for (Snapshot x : s.closed.values()) if (!x.alive()) return true;
		return false;
	}

	/**
	 * Removes steps whose pixels the garbage collector released to give other
	 * code memory, together with the steps that can only be reached through them.
	 */
	private void sweep() {
		Snapshot.pollReleased();
		for (;;) {
			Step dead = null;
			for (Step s : allSteps) if (hasReleased(s)) { dead = s; break; }
			if (dead == null) {
				holdTops();
				return;
			}
			if (dead.running()) { // a macro still running: it must not record a half step from here on
				dead.overflow = true;
				dead.openAtStart = null;
			}
			for (int id : idsOf(dead)) {
				truncate(undo, id, dead);
				truncate(redo, id, dead);
			}
			evictStep(dead, null);
			log("released '" + dead.command + "' to free memory (total " + mb(totalBytes) + ")");
		}
	}

	/** Snapshots held strongly: the newest step of every image. */
	private final Set<Snapshot> heldTops = new HashSet<>();

	/** Holds the newest undo step of every image strongly, so the plugin never has less than ImageJ's one level. */
	private void holdTops() {
		Set<Snapshot> now = new HashSet<>();
		for (Map.Entry<Integer, Deque<Step>> e : undo.entrySet()) {
			// the newest step with pixels (a selection or B&C step on top holds none)
			for (Step st : e.getValue()) {
				Snapshot s = st.before.get(e.getKey());
				if (s != null) {
					now.add(s);
					break;
				}
			}
		}
		for (Snapshot s : heldTops) if (!now.contains(s)) s.unhold();
		for (Snapshot s : now) s.hold();
		heldTops.clear();
		heldTops.addAll(now);
		// new snapshots start held; those that are not on top (redo, older) are released for the GC
		for (Step st : allSteps) {
			for (Snapshot s : st.before.values()) if (!now.contains(s)) s.unhold();
			for (Snapshot s : st.after.values()) s.unhold();
			for (Snapshot s : st.createdAfter.values()) s.unhold();
			// a closed image waiting to be written to disk stays (it is no copy, the image had these pixels anyway)
			for (Snapshot s : st.closed.values()) if (!s.spillQueued || s.onDisk()) s.unhold();
		}
	}

	/** Drops {@code step} and everything behind it in one image's stack (older undo, later redo). */
	private void truncate(Map<Integer, Deque<Step>> stacks, int id, Step step) {
		Deque<Step> d = stacks.get(id);
		if (d == null || !d.contains(step)) return;
		List<Step> behind = new ArrayList<>();
		boolean found = false;
		for (Step s : d) {
			if (s == step) found = true;
			else if (found) behind.add(s);
		}
		for (Step s : behind) {
			d.remove(s);
			dropSnapshots(s, id);
		}
	}

	/** Lets the GC take a step's pixels at once (evicted steps must not stay held). */
	private void unholdAll(Step s) {
		for (Snapshot x : s.before.values()) { x.unhold(); heldTops.remove(x); }
		for (Snapshot x : s.after.values()) x.unhold();
		for (Snapshot x : s.createdAfter.values()) x.unhold();
		for (Snapshot x : s.closed.values()) x.unhold();
	}

	private void dropAll(Step s) {
		totalBytes -= s.bytes();
		unholdAll(s);
		for (Map<Integer, Snapshot> m : Arrays.asList(s.before, s.after, s.createdAfter, s.closed))
			for (Snapshot x : m.values()) x.discard();
		s.rmBefore = s.rmAfter = null;
		s.rtBefore = s.rtAfter = null;
		s.before.clear();
		s.after.clear();
		s.created.clear();
		s.createdAfter.clear();
		s.closed.clear();
		s.parked.clear();
		s.reopened.clear();
		s.displayBefore.clear();
		s.displayAfter.clear();
		s.lightAtStart.clear();
		allSteps.remove(s);
	}

	/** After a step or restore: pixel checksum and display state are the new reference. */
	private void rememberState(ImagePlus imp) {
		rememberHash(imp);
		rememberDisplay(imp);
	}

	private void rememberHash(ImagePlus imp) {
		if (imp == null) return;
		rememberHash(imp, imp.getStack());
	}

	private void rememberHash(ImagePlus imp, ImageStack s) {
		if (imp.getSizeInBytes() > MAX_HASH_BYTES || s.isVirtual()) stateHash.remove(imp.getID());
		else stateHash.put(imp.getID(), checksum(imp, s));
	}

	/** Fast checksum over dimensions, type and all pixels of the stack. */
	static long checksum(ImagePlus imp) {
		return checksum(imp, imp.getStack());
	}

	static long checksum(ImagePlus imp, ImageStack s) {
		long h = 31L * s.getWidth() + s.getHeight();
		h = h * 31 + s.getSize();
		h = h * 31 + imp.getBitDepth();
		for (int i = 1; i <= s.getSize(); i++) {
			Object p = s.getPixels(i);
			int x;
			if (p instanceof byte[]) x = Arrays.hashCode((byte[]) p);
			else if (p instanceof short[]) x = Arrays.hashCode((short[]) p);
			else if (p instanceof float[]) x = Arrays.hashCode((float[]) p);
			else if (p instanceof int[]) x = Arrays.hashCode((int[]) p);
			else x = 0;
			h = h * 1000003L + x;
		}
		return h;
	}

	synchronized void clearAll() {
		generation++;
		for (Step s : allSteps)
			for (Map<Integer, Snapshot> m : Arrays.asList(s.before, s.after, s.createdAfter, s.closed))
				for (Snapshot x : m.values()) x.discard();
		closedImages.clear();
		closing.clear();
		tableTop = null;
		tooLargeNoted = false;
		stroke = null;
		for (Snapshot s : heldTops) s.unhold();
		heldTops.clear();
		for (Step s : allSteps) {
			for (Snapshot x : s.before.values()) x.unhold();
			for (Snapshot x : s.after.values()) x.unhold();
		}
		undo.clear();
		redo.clear();
		allSteps.clear();
		dirty.clear();
		stateHash.clear();
		recent.clear();
		openingByUs.clear();
		ambiguousOpen.clear();
		closingByUs.clear();
		displayBase.clear();
		pendingUi.clear();
		totalBytes = 0;
		current.clear();
	}

	static String mb(long bytes) {
		return String.format("%.1f MB", bytes / (1024.0 * 1024.0));
	}

	private void log(String msg) {
		if (debug) IJ.log("[Multi-Undo] " + msg);
	}

	static final String VERSION = versionOf();

	private static String versionOf() {
		String v = MultiUndo.class.getPackage() == null ? null : MultiUndo.class.getPackage().getImplementationVersion();
		return v == null ? "dev" : v;
	}

	private int errorsLogged;

	/** Always written to the Log window (at most 20 times per session), for bug reports. */
	private void error(String msg) {
		if (debug || errorsLogged++ < 20)
			IJ.log("[Multi-Undo " + VERSION + "] " + msg + (errorsLogged == 20 ? " (further errors not shown)" : ""));
	}

	/** The last reason per image why something was not recorded; shown when Cmd+Z falls through. */
	private final Map<Integer, String> noticeById = java.util.Collections.synchronizedMap(new HashMap<>());
	private volatile String lastNotice = "";

	/** Why something cannot be undone: in the status bar and in Multi Undo Status; in the Log only with the debug log on. */
	private void notice(int id, String msg) {
		lastNotice = msg;
		IJ.showStatus("Multi-Undo: " + msg);
		noticeById.put(id, msg);
		if (debug) IJ.log("[Multi-Undo] " + msg);
	}

	String lastNotice() { return lastNotice; }
}
