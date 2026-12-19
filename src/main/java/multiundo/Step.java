package multiundo;

import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * One undoable step: everything that ran on one thread from the first
 * recorded command until that thread ended (a menu command with its nested
 * IJ.run() calls, or a whole macro/script).
 * <p>
 * All maps are keyed by ImagePlus ID. An image that is closed and later
 * reopened gets a new ID; {@link #rekey} moves the entries over.
 */
final class Step {

	/** Name of the first recorded command (a marker step may get it later). */
	String command;
	final Thread thread;
	final long startTime = System.currentTimeMillis();
	/** True for a command we do not record; it only marks a period of command-caused image updates. */
	boolean marker;
	/** The step outgrew the memory limit: it records nothing more and cannot be undone. */
	boolean overflow;
	/** The image the step was started on (0 = none); redo of created images is offered there. */
	int origin;

	/** Images changed in place: state before the step. */
	final Map<Integer, Snapshot> before = new LinkedHashMap<>();
	/** Images changed in place: state the step produced; filled on undo, used by redo. */
	final Map<Integer, Snapshot> after = new LinkedHashMap<>();

	/** Open images that the step created (closed again by undo). */
	final List<Integer> created = new ArrayList<>();
	/** Images the step created, as they were when undo closed them (re-created by redo). */
	final Map<Integer, Snapshot> createdAfter = new LinkedHashMap<>();

	/** Images the step closed, as they were before it (re-opened by undo). */
	final Map<Integer, Snapshot> closed = new LinkedHashMap<>();
	/** Undo/redo history of the closed images, handed back when they are re-opened. */
	final Map<Integer, Parked> parked = new HashMap<>();
	/** Open images that undo re-opened (closed again by redo). */
	final List<Integer> reopened = new ArrayList<>();

	/** Display-only step (Brightness/Contrast without a command): display before / after. */
	final Map<Integer, DisplayState> displayBefore = new LinkedHashMap<>();
	final Map<Integer, DisplayState> displayAfter = new LinkedHashMap<>();
	/**
	 * Selection/overlay/display of the recorded images when the step started. At the
	 * step end an image whose pixels did not change but whose selection, overlay or
	 * LUT did keeps this as its displayBefore (a light step without pixels).
	 */
	final Map<Integer, DisplayState> lightAtStart = new LinkedHashMap<>();
	/** For display steps: time of the last change merged into this step. */
	long lastTouch;

	/** ROI Manager list / Results table before and after the step (only if it changed them; kept on the origin image). */
	Tables.RoiList rmBefore, rmAfter;
	Tables.Results rtBefore, rtAfter;
	/** Signatures of the list / table that undo or redo of this step expects to find (what it left behind). */
	long rmSigNow, rtSigNow;
	/** Where the window of a closed image was (re-opened there). */
	java.awt.Point location;

	/** IDs of the images open when the step started (null for steps that do not track this). */
	java.util.Set<Integer> openAtStart;

	/** 0 while the thread runs, else System.currentTimeMillis() at its end. */
	volatile long endTime;

	static final class Parked {
		final Deque<Step> undo, redo;

		Parked(Deque<Step> undo, Deque<Step> redo) {
			this.undo = undo;
			this.redo = redo;
		}
	}

	Step(String command, Thread thread) {
		this.command = command;
		this.thread = thread;
	}

	/** MultiUndo's clearAll() generation when the step started. */
	long generation;

	/** stepFinished() has run (it may be called early by an Undo, and again by the watcher). */
	volatile boolean finished;

	/** A marker of a command that may open images (File > Open, importers): it notes what it opened. */
	boolean opensImages;

	/** A brush stroke whose mouse button was released (it ends after a quiet moment). */
	volatile boolean released;
	/** A table-only step made while a macro or command ran (its Step or Thread): later table changes of that run merge into it. */
	Object during;
	/** Made by the table poll (not by a command's end). */
	boolean byPoll;

	boolean running() {
		return endTime == 0;
	}

	/** Can this step be undone from image {@code id}? */
	boolean undoableFrom(int id) {
		return before.containsKey(id) || created.contains(id) || displayBefore.containsKey(id)
			|| lightAtStart.containsKey(id)
			|| (id == origin && (rmBefore != null || rtBefore != null));
	}

	/** Can this step be redone from image {@code id}? */
	boolean redoableFrom(int id) {
		return after.containsKey(id) || reopened.contains(id) || displayAfter.containsKey(id)
			|| (id == origin && !createdAfter.isEmpty())
			|| (id == origin && (rmAfter != null || rtAfter != null));
	}

	boolean isEmpty() {
		return before.isEmpty() && after.isEmpty() && created.isEmpty() && createdAfter.isEmpty()
			&& closed.isEmpty() && reopened.isEmpty() && displayBefore.isEmpty() && displayAfter.isEmpty()
			&& lightAtStart.isEmpty() && !hasTables();
	}

	boolean hasTables() {
		return rmBefore != null || rmAfter != null || rtBefore != null || rtAfter != null;
	}

	long bytes() {
		long b = 0;
		if (rmBefore != null) b += rmBefore.bytes;
		if (rmAfter != null) b += rmAfter.bytes;
		if (rtBefore != null) b += rtBefore.bytes;
		if (rtAfter != null) b += rtAfter.bytes;
		for (Snapshot s : before.values()) b += s.bytes;
		for (Snapshot s : after.values()) b += s.bytes;
		for (Snapshot s : createdAfter.values()) b += s.bytes;
		for (Snapshot s : closed.values()) b += s.bytes;
		return b;
	}

	/** Image {@code from} was re-opened as {@code to}. */
	void rekey(int from, int to) {
		if (origin == from) origin = to;
		move(before, from, to);
		move(after, from, to);
		move(createdAfter, from, to);
		move(closed, from, to);
		move(displayBefore, from, to);
		move(displayAfter, from, to);
		move(lightAtStart, from, to);
		replace(created, from, to);
		replace(reopened, from, to);
	}

	private static <V> void move(Map<Integer, V> m, int from, int to) {
		V v = m.remove(from);
		if (v != null) m.put(to, v);
	}

	private static void replace(List<Integer> l, int from, int to) {
		int i = l.indexOf(from);
		if (i >= 0) l.set(i, to);
	}
}
