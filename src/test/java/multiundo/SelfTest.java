package multiundo;

import ij.Executer;
import ij.IJ;
import ij.ImageJ;
import ij.ImagePlus;
import ij.Macro;
import ij.Prefs;
import ij.WindowManager;
import ij.gui.Roi;

import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;

/**
 * End-to-end test against a real ImageJ 1 GUI. Each command runs the way a menu
 * click does: on its own thread through {@link Executer}, so the command
 * listener sees exactly what it sees in Fiji.
 * Run it inside Fiji through src/test/resources/selftest.ijm (see README, "Self test").
 */
public class SelfTest {

	private static final List<String> failures = new ArrayList<>();
	private static int passed;

	public static void main(String[] args) throws Exception {
		Prefs.set(MultiUndo.PREF_PERCENT, 25);
		Prefs.set(MultiUndo.PREF_DEBUG, true);
		if (IJ.getInstance() == null) new ImageJ();
		runAll();
		System.exit(failures.isEmpty() ? 0 : 1);
	}

	private interface Test { void run() throws Exception; }

	/** Entry point when started inside a running Fiji. */
	public static String runAll() throws Exception {
		Prefs.set(MultiUndo.PREF_DEBUG, true);
		MultiUndo mu = MultiUndo.install();
		mu.loadPrefs();
		mu.clearAll();
		failures.clear();
		passed = 0;

		Test[] tests = {
			SelfTest::testSingleImageMultiLevel, SelfTest::testStack, SelfTest::test8BitConversion,
			SelfTest::testCrop, SelfTest::testImageCalculator, SelfTest::testMacroIsOneStep,
			SelfTest::testOverLimit, SelfTest::testDuplicate, SelfTest::testInteractiveFallback,
			SelfTest::testSplitChannelsComposite, SelfTest::testSplitChannelsRGB,
			SelfTest::testDuplicateUndoCloses, SelfTest::testBrightnessContrast,
			SelfTest::testCompositeChannelDisplay,
			// edge cases
			SelfTest::testBrightnessContrastApply,
			SelfTest::testMacroTemporaryImages, SelfTest::testMacroOverLimit,
			SelfTest::testPooledThread, SelfTest::testVirtualStack, SelfTest::testDuplicateRedo,
			SelfTest::testMacroImageBeforeFirstCommand, SelfTest::testMenuCommandWhileMacroRuns,
			SelfTest::testCommandRightAfterUndo,
			SelfTest::testUndoWithoutRoomForRedo, SelfTest::testCreatedVirtualStack,
			SelfTest::testSelectionUndo, SelfTest::testOverlayUndo, SelfTest::testLutUndo,
			SelfTest::testLightCommandNoCopy, SelfTest::testLightSafetyNet, SelfTest::testReleasedSnapshots,
			SelfTest::testEdtCommands, SelfTest::testHeapGuard, SelfTest::testFlattenNotLight, SelfTest::testDepthLimit,
			SelfTest::testLongLivedThread, SelfTest::testHoldUnderLightStep, SelfTest::testEdtDialogCommand,
			SelfTest::testEdtSplitChannels, SelfTest::testImagesToStack, SelfTest::testDisabled, SelfTest::testMarkersBounded,
			SelfTest::testRapidUndo, SelfTest::testSliceScrollNotEdit, SelfTest::testRenameKept,
			SelfTest::testDuplicateOriginalClosed, SelfTest::testCreatedKeepsRedo, SelfTest::testImportNotRecorded,
			SelfTest::testReenableMacroImage, SelfTest::testPerImageLimit, SelfTest::testDisableWhileRunning,
			SelfTest::testOpenDuringMacro, SelfTest::testReenableViaPrefs, SelfTest::testReopenedKeepsChanges,
			SelfTest::testPlotNotClosed, SelfTest::testLockedImage,
			SelfTest::testPaste,
			SelfTest::testAnimationRunning, SelfTest::testMakeCompositeFromFile,
			SelfTest::testDiskSpill, SelfTest::testDiskOff, SelfTest::testDiskCleanupSafe,
			SelfTest::testBrushStroke, SelfTest::testRoiManagerUndo,
			SelfTest::testResultsUndo, SelfTest::testReopenClosed,
			SelfTest::testMeasuringMacro, SelfTest::testRoiRestoreExact, SelfTest::testDiskReadFailure,
			SelfTest::testStrokeWithoutRoom, SelfTest::testManualTableStepsSeparate, SelfTest::testCompositeCreateRace,
			SelfTest::testLineWidthKept, SelfTest::testKeepingLineWidth, SelfTest::testLineWidthAfterDisplayChange,
			SelfTest::testLineWidthAfterTypeChange, SelfTest::testDisplayAfterTypeChangeWhileMacroWaits,
			SelfTest::testNoEdtBlockOnWindowManager,
			SelfTest::testHyperstackDimensionUndo, // last: a deadlock here would hang all later tests
		};
		for (int i = 0; i < tests.length; i++) {
			try {
				tests[i].run();
			} catch (Throwable e) {
				java.io.StringWriter sw = new java.io.StringWriter();
				e.printStackTrace(new java.io.PrintWriter(sw));
				failures.add("test #" + (i + 1) + " threw " + sw.toString().replace("\n", "\n      "));
			}
		}

		Prefs.set(MultiUndo.PREF_DEBUG, false); // do not leave the debug log on in the user's prefs
		mu.loadPrefs();
		String summary = "SELFTEST " + passed + " passed, " + failures.size() + " failed";
		for (String f : failures) summary += "\n  FAIL " + f;
		System.out.println(summary);
		IJ.log(summary);
		return summary;
	}

	/** Runs only the named test methods (comma separated), e.g. for a quick check of one feature. */
	public static String runSome(String names) throws Exception {
		Prefs.set(MultiUndo.PREF_DEBUG, true);
		MultiUndo mu = MultiUndo.install();
		mu.loadPrefs();
		mu.clearAll();
		failures.clear();
		passed = 0;
		for (String n : names.split(",")) {
			try {
				SelfTest.class.getDeclaredMethod(n.trim()).invoke(null);
			} catch (Throwable e) {
				failures.add(n + " threw " + (e.getCause() != null ? e.getCause() : e));
			}
		}
		Prefs.set(MultiUndo.PREF_DEBUG, false);
		mu.loadPrefs();
		String summary = "SELFTEST " + passed + " passed, " + failures.size() + " failed";
		for (String f : failures) summary += "\n  FAIL " + f;
		System.out.println(summary);
		return summary;
	}

	// ------------------------------------------------------------------ tests

	static void testSingleImageMultiLevel() throws Exception {
		ImagePlus imp = show(IJ.createImage("single", "8-bit ramp", 400, 300, 1));
		IJ.run(imp, "Add Specified Noise...", "standard=40"); // not via Executer thread: setup only
		String s0 = hash(imp);
		cmd(imp, "Gaussian Blur...", "sigma=2");
		String s1 = hash(imp);
		cmd(imp, "Invert", "");
		String s2 = hash(imp);
		cmd(imp, "Gaussian Blur...", "sigma=5");
		String s3 = hash(imp);
		check("single: commands changed pixels", !s0.equals(s1) && !s1.equals(s2) && !s2.equals(s3));
		cmd(imp, "Undo", "");
		check("single: undo 1 -> after invert", hash(imp).equals(s2));
		cmd(imp, "Undo", "");
		check("single: undo 2 -> after blur", hash(imp).equals(s1));
		cmd(imp, "Undo", "");
		check("single: undo 3 -> original", hash(imp).equals(s0));
		cmd(imp, "Redo", "");
		check("single: redo 1", hash(imp).equals(s1));
		cmd(imp, "Redo", "");
		check("single: redo 2", hash(imp).equals(s2));
		cmd(imp, "Undo", "");
		cmd(imp, "Add...", "value=10");
		check("single: new command clears redo", MultiUndo.getInstance().redoCount(imp.getID()) == 0);
		close(imp);
	}

	static void testStack() throws Exception {
		ImagePlus imp = show(IJ.createImage("stack", "16-bit random", 256, 256, 20));
		String s0 = hash(imp);
		cmd(imp, "Gaussian Blur...", "sigma=2 stack");
		check("stack: blur changed stack", !hash(imp).equals(s0));
		cmd(imp, "Undo", "");
		check("stack: undo restores all slices", hash(imp).equals(s0));
		close(imp);
	}

	static void test8BitConversion() throws Exception {
		ImagePlus imp = show(IJ.createImage("float", "32-bit ramp", 300, 200, 1));
		imp.getCalibration().pixelWidth = 0.5;
		imp.getCalibration().setUnit("um");
		String unit0 = imp.getCalibration().getUnit(); // ImageJ turns "um" into "\u00b5m"
		imp.setDisplayRange(0.1, 0.7);
		String s0 = hash(imp);
		cmd(imp, "8-bit", "");
		check("8-bit: converted", imp.getBitDepth() == 8);
		cmd(imp, "Undo", "");
		check("8-bit: type restored", imp.getBitDepth() == 32);
		check("8-bit: pixels restored", hash(imp).equals(s0));
		check("8-bit: display range restored",
			Math.abs(imp.getDisplayRangeMin() - 0.1) < 1e-6 && Math.abs(imp.getDisplayRangeMax() - 0.7) < 1e-6);
		check("8-bit: calibration restored",
			imp.getCalibration().pixelWidth == 0.5 && unit0.equals(imp.getCalibration().getUnit()));
		cmd(imp, "Redo", "");
		check("8-bit: redo converts again", imp.getBitDepth() == 8);
		close(imp);
	}

	static void testCrop() throws Exception {
		ImagePlus imp = show(IJ.createImage("crop", "8-bit random", 300, 200, 3));
		String s0 = hash(imp);
		imp.setRoi(new Roi(10, 20, 100, 50));
		cmd(imp, "Crop", "");
		check("crop: cropped", imp.getWidth() == 100 && imp.getHeight() == 50);
		cmd(imp, "Undo", "");
		check("crop: size restored", imp.getWidth() == 300 && imp.getHeight() == 200 && imp.getStackSize() == 3);
		check("crop: pixels restored", hash(imp).equals(s0));
		Roi r = imp.getRoi();
		check("crop: roi restored", r != null && r.getBounds().width == 100 && r.getBounds().x == 10);
		close(imp);
	}

	static void testImageCalculator() throws Exception {
		ImagePlus a = show(IJ.createImage("calcA", "8-bit random", 200, 200, 1));
		ImagePlus b = show(IJ.createImage("calcB", "8-bit ramp", 200, 200, 1));
		String a0 = hash(a), b0 = hash(b);
		// Active image is A; the calculator modifies image1 = A in place.
		cmd(a, "Image Calculator...", "image1=calcA operation=Subtract image2=calcB");
		check("calc: A changed", !hash(a).equals(a0));
		cmd(a, "Undo", "");
		check("calc: undo restores A", hash(a).equals(a0));
		check("calc: B untouched", hash(b).equals(b0));
		// Active image is B, but image1 = A is modified: only the active image is snapshotted.
		cmd(b, "Image Calculator...", "image1=calcA operation=Subtract image2=calcB");
		boolean undoableFromA = MultiUndo.getInstance().undoCount(a.getID()) > 0;
		info("calc with other active image: undo available for A = " + undoableFromA + " (known limitation if false)");
		close(a);
		close(b);
	}

	static void testMacroIsOneStep() throws Exception {
		ImagePlus imp = show(IJ.createImage("macro", "8-bit random", 300, 300, 1));
		String s0 = hash(imp);
		int before = MultiUndo.getInstance().undoCount(imp.getID());
		runInThread("Run$_macro-test", imp, () ->
			IJ.runMacro("run('Gaussian Blur...', 'sigma=2'); run('Invert'); run('Add...', 'value=25'); run('Median...', 'radius=2');"));
		int after = MultiUndo.getInstance().undoCount(imp.getID());
		check("macro: one step for 4 commands (" + before + " -> " + after + ")", after == before + 1);
		cmd(imp, "Undo", "");
		check("macro: one undo restores state before macro", hash(imp).equals(s0));
		close(imp);
	}

	static void testOverLimit() throws Exception {
		MultiUndo mu = MultiUndo.getInstance();
		long limit = mu.limitBytes();
		int slices = (int) (limit / (512L * 512 * 4)) + 5; // 32-bit, just above the limit
		ImagePlus imp;
		try {
			imp = show(IJ.createImage("big", "32-bit black", 512, 512, slices));
		} catch (OutOfMemoryError e) {
			info("over limit: could not allocate test stack, skipped");
			return;
		}
		cmd(imp, "Add...", "value=1 stack");
		check("over limit: step skipped (" + MultiUndo.mb((long) imp.getSizeInBytes()) + " > "
			+ MultiUndo.mb(limit) + ")", mu.undoCount(imp.getID()) == 0);
		check("over limit: memory accounting stays within limit", mu.usedBytes() <= limit);
		close(imp);
	}

	static void testDuplicate() throws Exception {
		ImagePlus imp = show(IJ.createImage("orig", "8-bit random", 200, 200, 1));
		int n0 = WindowManager.getImageCount();
		cmd(imp, "Duplicate...", "title=copy");
		check("duplicate: new image opened", WindowManager.getImageCount() == n0 + 1);
		check("duplicate: no undo entry on original (unchanged)", MultiUndo.getInstance().undoCount(imp.getID()) == 0);
		ImagePlus copy = WindowManager.getImage("copy");
		if (copy != null) close(copy);
		close(imp);
	}

	static void testInteractiveFallback() throws Exception {
		ImagePlus imp = show(IJ.createImage("paint", "8-bit black", 200, 200, 1));
		cmd(imp, "Add...", "value=50");
		String s1 = hash(imp);
		Thread.sleep(1500); // past the grace period
		// Simulate a paint stroke: ImageJ tools call Undo.setup(...) and change pixels directly.
		imp.getProcessor().snapshot();
		ij.Undo.setup(ij.Undo.FILTER, imp);
		imp.getProcessor().setColor(255);
		imp.getProcessor().fillOval(50, 50, 40, 40);
		imp.updateAndDraw();
		Thread.sleep(500);
		check("interactive: paint changed pixels", !hash(imp).equals(s1));
		cmd(imp, "Undo", "");
		check("interactive: first undo uses ImageJ undo (paint gone)", hash(imp).equals(s1));
		cmd(imp, "Undo", "");
		check("interactive: second undo is ours (Add gone)", imp.getProcessor().getStatistics().max == 0);
		close(imp);

		// Two strokes: ImageJ's undo takes the last one, then Cmd+Z must continue in our history.
		imp = show(IJ.createImage("paint2", "8-bit black", 200, 200, 1));
		cmd(imp, "Add...", "value=50");
		Thread.sleep(1500);
		for (int i = 0; i < 2; i++) {
			imp.getProcessor().snapshot();
			ij.Undo.setup(ij.Undo.FILTER, imp);
			imp.getProcessor().setColor(255);
			imp.getProcessor().fillOval(20 + 80 * i, 50, 40, 40);
			imp.updateAndDraw();
			Thread.sleep(500);
		}
		cmd(imp, "Undo", "");  // ImageJ: second stroke gone
		Thread.sleep(500);
		cmd(imp, "Undo", "");  // ours: back to before "Add"
		check("two strokes: second undo continues in our history (no toggling)",
			imp.getProcessor().getStatistics().max == 0);
		cmd(imp, "Redo", "");
		check("two strokes: redo brings back Add and the first stroke",
			imp.getProcessor().getStatistics().max == 255 && imp.getProcessor().getPixel(140, 70) == 50);
		close(imp);
	}

	static void testSplitChannelsComposite() throws Exception {
		ImagePlus src = IJ.createImage("comp", "16-bit random", 200, 150, 3);
		src.setDimensions(3, 1, 1);
		ij.CompositeImage ci = new ij.CompositeImage(src, ij.IJ.COMPOSITE);
		ci.getCalibration().pixelWidth = 0.25;
		show(ci);
		String s0 = hash(ci);
		cmd(ci, "Gaussian Blur...", "sigma=2 stack");
		String s1 = hash(ci);
		check("split: blur changed composite", !s1.equals(s0));
		int n0 = WindowManager.getImageCount();
		cmd(ci, "Split Channels", "");
		ImagePlus c2 = WindowManager.getImage("C2-comp");
		check("split: original closed and 3 channels opened",
			WindowManager.getImage("comp") == null && c2 != null && WindowManager.getImageCount() == n0 + 2);
		if (c2 == null) return;
		check("split: undo available from a channel", MultiUndo.getInstance().undoCount(c2.getID()) == 1);
		cmd(c2, "Undo", "");
		ImagePlus back = WindowManager.getImage("comp");
		check("split undo: channels closed",
			WindowManager.getImage("C1-comp") == null && WindowManager.getImage("C2-comp") == null && WindowManager.getImage("C3-comp") == null);
		check("split undo: composite re-opened", back != null && back.isComposite() && back.getNChannels() == 3);
		if (back == null) return;
		check("split undo: pixels as before split", hash(back).equals(s1));
		check("split undo: calibration kept", back.getCalibration().pixelWidth == 0.25);
		check("split undo: older history kept (blur undoable)", MultiUndo.getInstance().undoCount(back.getID()) == 1);
		cmd(back, "Undo", "");
		check("split undo: then blur undone", hash(back).equals(s0));
		cmd(back, "Redo", "");
		check("split redo: blur again", hash(back).equals(s1));
		cmd(back, "Redo", "");
		ImagePlus c1 = WindowManager.getImage("C1-comp");
		check("split redo: split again", WindowManager.getImage("comp") == null && c1 != null
			&& WindowManager.getImage("C3-comp") != null);
		if (c1 != null) {
			cmd(c1, "Undo", "");
			ImagePlus again = WindowManager.getImage("comp");
			check("split: undo after redo re-opens composite", again != null && hash(again).equals(s1));
			if (again != null) close(again);
		}
		for (String t : new String[] {"C1-comp", "C2-comp", "C3-comp"}) {
			ImagePlus x = WindowManager.getImage(t);
			if (x != null) close(x);
		}
	}

	static void testSplitChannelsRGB() throws Exception {
		ImagePlus rgb = show(IJ.createImage("rgb", "RGB random", 160, 120, 1));
		String s0 = hash(rgb);
		cmd(rgb, "Split Channels", "");
		ImagePlus g = WindowManager.getImage("rgb (green)");
		check("split RGB: 3 channel images", g != null && WindowManager.getImage("rgb") == null);
		if (g == null) return;
		cmd(g, "Undo", "");
		ImagePlus back = WindowManager.getImage("rgb");
		check("split RGB undo: RGB re-opened, channels closed", back != null && back.getBitDepth() == 24
			&& WindowManager.getImage("rgb (green)") == null);
		if (back != null) {
			check("split RGB undo: pixels identical", hash(back).equals(s0));
			close(back);
		}
	}

	static void testDuplicateUndoCloses() throws Exception {
		ImagePlus imp = show(IJ.createImage("dorig", "8-bit random", 100, 100, 1));
		cmd(imp, "Duplicate...", "title=dcopy");
		ImagePlus copy = WindowManager.getImage("dcopy");
		check("duplicate: copy has an undo step", copy != null && MultiUndo.getInstance().undoCount(copy.getID()) == 1);
		if (copy != null) {
			cmd(copy, "Undo", "");
			check("duplicate: undo closes the copy", WindowManager.getImage("dcopy") == null);
			cmd(imp, "Redo", "");
		}
		close(imp);
	}

	/** Uses the real B&C window and drags its sliders the way a mouse does (AdjustmentEvents). */
	static void testBrightnessContrast() throws Exception {
		ImagePlus imp = IJ.createImage("bc", "16-bit ramp", 300, 200, 1);
		imp.setDisplayRange(0, 65535);
		show(imp);
		Thread.sleep(1500);
		double[] r0 = range(imp);
		cmd(imp, "Brightness/Contrast...", "");
		Thread.sleep(1500);
		java.awt.Window ca = null;
		for (java.awt.Window w : java.awt.Window.getWindows())
			if (w instanceof ij.plugin.frame.ContrastAdjuster && w.isVisible()) ca = w;
		check("B&C: window open", ca != null);
		if (ca == null) { close(imp); return; }
		List<java.awt.Scrollbar> bars = new ArrayList<>();
		collectScrollbars(ca, bars);
		check("B&C: sliders found (" + bars.size() + ")", bars.size() >= 2);
		if (bars.size() < 2) { ca.dispose(); close(imp); return; }
		int undo0 = MultiUndo.getInstance().undoCount(imp.getID());
		drag(bars.get(0), 30, 10); // minimum slider: one drag of 10 small moves
		Thread.sleep(2000);
		double[] r1 = range(imp);
		drag(bars.get(1), 200, 10); // maximum slider: a second drag
		Thread.sleep(2000);
		double[] r2 = range(imp);
		check("B&C: drags changed the display range", !same(r0, r1) && !same(r1, r2));
		check("B&C: two drags = two undo steps (" + (MultiUndo.getInstance().undoCount(imp.getID()) - undo0) + ")",
			MultiUndo.getInstance().undoCount(imp.getID()) == undo0 + 2);
		cmd(imp, "Undo", "");
		check("B&C undo 1: range after first drag " + fmt(range(imp)) + " vs " + fmt(r1), same(range(imp), r1));
		cmd(imp, "Undo", "");
		check("B&C undo 2: original range " + fmt(range(imp)) + " vs " + fmt(r0), same(range(imp), r0));
		cmd(imp, "Redo", "");
		check("B&C redo: range after first drag", same(range(imp), r1));
		((ij.plugin.frame.ContrastAdjuster) ca).close();
		close(imp);
	}

	/** A per-channel display change on a composite, as B&C does it (no command). */
	static void testCompositeChannelDisplay() throws Exception {
		ImagePlus src = IJ.createImage("bccomp", "16-bit ramp", 200, 150, 3);
		src.setDimensions(3, 1, 1);
		ij.CompositeImage ci = new ij.CompositeImage(src, ij.IJ.COMPOSITE);
		show(ci);
		Thread.sleep(1500);
		ci.setC(2);
		double[] r0 = range(ci);
		ci.setDisplayRange(1000, 5000);
		ci.updateChannelAndDraw();
		Thread.sleep(2000);
		check("composite display: change recorded", MultiUndo.getInstance().undoCount(ci.getID()) == 1);
		cmd(ci, "Undo", "");
		ci.setC(2);
		check("composite display: channel 2 range restored " + fmt(range(ci)) + " vs " + fmt(r0), same(range(ci), r0));
		close(ci);
	}

	// ------------------------------------------------- edge cases

	/** Undo must replace the StackWindow without deadlocking. */
	static void testHyperstackDimensionUndo() throws Exception {
		ImagePlus imp = IJ.createImage("hyper", "8-bit random", 120, 90, 6);
		imp.setDimensions(2, 3, 1);
		imp.setOpenAsHyperStack(true);
		show(imp);
		String s0 = hash(imp);
		cmd(imp, "Properties...", "channels=3 slices=2 frames=1");
		check("hyper: dimensions changed", imp.getNChannels() == 3 && imp.getNSlices() == 2);
		long t0 = System.currentTimeMillis();
		boolean done = cmdWithin(imp, "Undo", "", 20000);
		check("hyper: undo finished without deadlock (" + (System.currentTimeMillis() - t0) + " ms)", done);
		if (!done) return; // Fiji is stuck; the remaining tests would hang too
		check("hyper: dimensions restored", imp.getNChannels() == 2 && imp.getNSlices() == 3);
		check("hyper: pixels restored", hash(imp).equals(s0));
		close(imp);
	}

	/** B&C "Apply" changes pixels; Cmd+Z must bring the pixels back. */
	static void testBrightnessContrastApply() throws Exception {
		ImagePlus imp = show(IJ.createImage("apply", "8-bit ramp", 256, 100, 1));
		Thread.sleep(1500);
		String s0 = hash(imp);
		cmd(imp, "Brightness/Contrast...", "");
		Thread.sleep(1500);
		java.awt.Window ca = null;
		for (java.awt.Window w : java.awt.Window.getWindows())
			if (w instanceof ij.plugin.frame.ContrastAdjuster && w.isVisible()) ca = w;
		if (ca == null) { check("apply: B&C window open", false); close(imp); return; }
		List<java.awt.Scrollbar> bars = new ArrayList<>();
		collectScrollbars(ca, bars);
		drag(bars.get(0), 60, 5);
		Thread.sleep(2000);
		java.awt.Button apply = findButton(ca, "Apply");
		check("apply: Apply button found", apply != null);
		if (apply == null) { ((ij.plugin.frame.ContrastAdjuster) ca).close(); close(imp); return; }
		java.awt.EventQueue.invokeAndWait(() -> {
			java.awt.event.ActionEvent ev = new java.awt.event.ActionEvent(apply, java.awt.event.ActionEvent.ACTION_PERFORMED, "Apply");
			for (java.awt.event.ActionListener l : apply.getActionListeners()) l.actionPerformed(ev);
		});
		// ImageJ asks "Apply Lookup Table?": confirm it like the user would.
		java.awt.Button ok = null;
		for (int i = 0; i < 50 && ok == null; i++) {
			Thread.sleep(100);
			for (java.awt.Window w : java.awt.Window.getWindows())
				if (w instanceof java.awt.Dialog && w.isVisible() && "Apply Lookup Table?".equals(((java.awt.Dialog) w).getTitle()))
					ok = findButton(w, "  OK  ") != null ? findButton(w, "  OK  ") : findButton(w, "OK");
		}
		check("apply: confirmation dialog found", ok != null);
		if (ok != null) {
			// Click as a person would: not within milliseconds of the dialog appearing, and through the
			// event queue (disposing a dialog that fast, or from inside AWT's own handling, can crash the
			// JDK's Metal renderer on macOS).
			Thread.sleep(500);
			java.awt.Toolkit.getDefaultToolkit().getSystemEventQueue().postEvent(
				new java.awt.event.ActionEvent(ok, java.awt.event.ActionEvent.ACTION_PERFORMED, ok.getLabel()));
		}
		Thread.sleep(2500);
		closeDialogs();
		String s1 = hash(imp);
		check("apply: pixels changed by Apply", !s1.equals(s0));
		cmd(imp, "Undo", "");
		check("apply: first undo brings the pixels back", hash(imp).equals(s0));
		((ij.plugin.frame.ContrastAdjuster) ca).close();
		close(imp);
	}

	/** Images a macro opens and closes itself are not kept, and undo does not re-open them. */
	static void testMacroTemporaryImages() throws Exception {
		MultiUndo mu = MultiUndo.getInstance();
		int open0 = WindowManager.getImageCount();
		long used0 = mu.usedBytes();
		// A batch macro: its first command runs on 'keep', then it opens, changes and closes temporary images.
		// (An image a macro creates before its first command cannot be told apart from the user's own.)
		runInThread("Run$_macro-temp", null, () -> IJ.runMacro(
			"newImage('keep', '8-bit random', 100, 100, 1); run('Invert');"
			+ "for (i=0; i<5; i++) { newImage('tmp'+i, '8-bit random', 400, 400, 5); run('Invert', 'stack'); close(); }"
			+ "selectImage('keep');"));
		ImagePlus keep = WindowManager.getImage("keep");
		check("macro temp: only 'keep' left open", keep != null && WindowManager.getImageCount() == open0 + 1);
		check("macro temp: no memory kept for closed temporary images (" + MultiUndo.mb(mu.usedBytes() - used0) + ")",
			mu.usedBytes() - used0 < 1024 * 1024);
		if (keep == null) return;
		cmd(keep, "Undo", "");
		// 'keep' is the macro's own result: it could not be brought back, so undo leaves it open (no data loss),
		// and re-opens no temporary image.
		check("macro temp: undo leaves 'keep' open and re-opens no temporary image",
			WindowManager.getImage("keep") != null && WindowManager.getImage("tmp0") == null
				&& WindowManager.getImage("tmp4") == null && WindowManager.getImageCount() == open0 + 1);
		if (WindowManager.getImage("keep") != null) close(keep);
	}

	/** One macro step may not grow beyond the memory limit. */
	static void testMacroOverLimit() throws Exception {
		MultiUndo mu = MultiUndo.getInstance();
		double pct = mu.getPercent();
		Prefs.set(MultiUndo.PREF_PERCENT, 1); // 1 % of the heap
		mu.loadPrefs();
		long limit = mu.limitBytes();
		int mb = (int) (limit / (1024 * 1024) / 3) + 1; // three images together exceed the limit
		ImagePlus[] imgs = new ImagePlus[4];
		for (int i = 0; i < imgs.length; i++)
			imgs[i] = show(IJ.createImage("big" + i, "8-bit random", 1024, 1024, mb));
		runInThread("Run$_macro-big", null, () -> IJ.runMacro(
			"for (i=0; i<4; i++) { selectImage('big'+i); run('Invert', 'stack'); }"));
		check("macro over limit: used " + MultiUndo.mb(mu.usedBytes()) + " <= limit " + MultiUndo.mb(limit),
			mu.usedBytes() <= limit);
		boolean anyUndo = false;
		for (ImagePlus i : imgs) anyUndo |= mu.undoCount(i.getID()) > 0;
		check("macro over limit: step not undoable (no partial undo)", !anyUndo);
		Prefs.set(MultiUndo.PREF_PERCENT, pct);
		mu.loadPrefs();
		for (ImagePlus i : imgs) close(i);
	}

	/** A script on a pooled thread is one step per task, and undo is not blocked afterwards. */
	static void testPooledThread() throws Exception {
		ImagePlus imp = show(IJ.createImage("pool", "8-bit random", 200, 200, 1));
		String s0 = hash(imp);
		java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newCachedThreadPool();
		try {
			pool.submit(() -> IJ.run(imp, "Invert", "")).get();
			String s1 = hash(imp);
			Thread.sleep(1500);
			pool.submit(() -> IJ.run(imp, "Add...", "value=10")).get(); // same pooled thread, next task
			Thread.sleep(1500);
			check("pool: two tasks = two steps (" + MultiUndo.getInstance().undoCount(imp.getID()) + ")",
				MultiUndo.getInstance().undoCount(imp.getID()) == 2);
			cmd(imp, "Undo", "");
			check("pool: undo works while the pool thread lives", hash(imp).equals(s1));
			cmd(imp, "Undo", "");
			check("pool: second undo -> original", hash(imp).equals(s0));
		} finally {
			pool.shutdown();
		}
		close(imp);
	}

	/** Virtual stacks are not loaded into RAM and stay virtual. */
	static void testVirtualStack() throws Exception {
		java.io.File dir = java.nio.file.Files.createTempDirectory("multiundo-virtual").toFile();
		for (int i = 0; i < 4; i++)
			IJ.saveAsTiff(IJ.createImage("s" + i, "8-bit random", 100, 100, 1), new java.io.File(dir, "s" + i + ".tif").getPath());
		ImagePlus imp = ij.plugin.FolderOpener.open(dir.getPath(), "virtual");
		show(imp);
		check("virtual: test stack is virtual", imp.getStack().isVirtual());
		long used0 = MultiUndo.getInstance().usedBytes();
		cmd(imp, "Add...", "value=10 slice");
		check("virtual: no snapshot taken", MultiUndo.getInstance().usedBytes() == used0
			&& MultiUndo.getInstance().undoCount(imp.getID()) == 0);
		check("virtual: still virtual", imp.getStack().isVirtual());
		close(imp);
		for (java.io.File f : dir.listFiles()) f.delete();
		dir.delete();
	}

	/** Redo after undoing a Duplicate re-creates the copy. */
	static void testDuplicateRedo() throws Exception {
		ImagePlus imp = show(IJ.createImage("rorig", "8-bit random", 100, 100, 1));
		cmd(imp, "Duplicate...", "title=rcopy");
		ImagePlus copy = WindowManager.getImage("rcopy");
		if (copy == null) { check("dup redo: copy created", false); close(imp); return; }
		String h = hash(copy);
		cmd(copy, "Undo", "");
		check("dup redo: undo closed copy", WindowManager.getImage("rcopy") == null);
		cmd(imp, "Redo", "");
		ImagePlus again = WindowManager.getImage("rcopy");
		check("dup redo: redo from the original re-creates the copy", again != null && hash(again).equals(h));
		if (again != null) close(again);
		close(imp);
		check("memory: nothing left after closing everything (" + MultiUndo.mb(MultiUndo.getInstance().usedBytes()) + ")",
			WindowManager.getImageCount() > 0 || MultiUndo.getInstance().usedBytes() == 0);
	}

	// ------------------------------------------------- macros and concurrency

	/** A macro's own image, created before its first command, is not re-opened by undo. */
	static void testMacroImageBeforeFirstCommand() throws Exception {
		int open0 = WindowManager.getImageCount();
		runInThread("Run$_macro-first", null, () -> IJ.runMacro(
			"newImage('first', '8-bit random', 300, 300, 3); run('Invert', 'stack'); close();"
			+ "newImage('result', '8-bit random', 100, 100, 1); run('Invert');"));
		ImagePlus result = WindowManager.getImage("result");
		check("macro first: only 'result' open", result != null && WindowManager.getImageCount() == open0 + 1);
		if (result == null) return;
		cmd(result, "Undo", "");
		check("macro first: undo leaves 'result' open (no way back) and does not re-open 'first'",
			WindowManager.getImage("result") != null && WindowManager.getImage("first") == null
				&& WindowManager.getImageCount() == open0 + 1);
		if (WindowManager.getImage("result") != null) close(result);
	}

	/** A menu command on an image while an unrelated macro runs is undone in place, never closed. */
	static void testMenuCommandWhileMacroRuns() throws Exception {
		Thread bg = new Thread(() -> IJ.runMacro("newImage('bgimg', '8-bit random', 120, 120, 1); wait(5000);"),
			"Run$_background-macro");
		bg.start();
		ImagePlus img = null;
		for (int i = 0; i < 50 && img == null; i++) { Thread.sleep(100); img = WindowManager.getImage("bgimg"); }
		if (img == null) { check("macro bg: image opened", false); bg.join(10000); return; }
		Thread.sleep(500);
		String s0 = hash(img);
		cmd(img, "Invert", "");   // the user's menu command, on its own thread
		cmd(img, "Undo", "");
		check("macro bg: undo kept the image open", WindowManager.getImage(img.getID()) != null);
		check("macro bg: undo restored its pixels", hash(img).equals(s0));
		bg.join(10000);
		close(img);
	}

	/** A command started right after a menu Undo works on the restored image. */
	static void testCommandRightAfterUndo() throws Exception {
		ImagePlus imp = show(IJ.createImage("race", "8-bit black", 2000, 2000, 4));
		cmd(imp, "Add...", "value=20 stack");
		cmd(imp, "Add...", "value=30 stack");
		Thread u = new Thread(() -> new Executer("Undo").run(), "Undo");
		Thread c = new Thread(() -> {
			Macro.setOptions("value=5 stack");
			new Executer("Add...").run();
			Macro.setOptions(null);
		}, "Add...");
		WindowManager.setTempCurrentImage(u, imp);
		WindowManager.setTempCurrentImage(c, imp);
		u.start();
		u.join(30000); // the menu Undo returns at once; the restore is still running
		c.start();
		c.join(60000);
		MultiUndo.getInstance().awaitRestore(30000);
		Thread.sleep(500);
		int v = imp.getStack().getProcessor(4).get(10, 10);
		check("race: Add after Undo works on the restored image (20+5=25, got " + v + ")", v == 25);
		close(imp);
	}

	/** Undo needs memory for the way back; without room it still undoes, just without redo. */
	static void testUndoWithoutRoomForRedo() throws Exception {
		MultiUndo mu = MultiUndo.getInstance();
		double pct = mu.getPercent();
		Prefs.set(MultiUndo.PREF_PERCENT, 1);
		mu.loadPrefs();
		long limit = mu.limitBytes();
		int side = (int) Math.sqrt(limit * 0.3);
		ImagePlus imp = show(IJ.createImage("grow", "8-bit random", side, side, 1));
		String s0 = hash(imp);
		cmd(imp, "Size...", "width=" + (2 * side) + " height=" + (2 * side) + " depth=1 average interpolation=None");
		check("no room: image grew (" + imp.getWidth() + ")", imp.getWidth() == 2 * side);
		cmd(imp, "Undo", "");
		check("no room: undo restored the original", imp.getWidth() == side && hash(imp).equals(s0));
		check("no room: no redo kept, used " + MultiUndo.mb(mu.usedBytes()) + " <= " + MultiUndo.mb(limit),
			mu.redoCount(imp.getID()) == 0 && mu.usedBytes() <= limit);
		Prefs.set(MultiUndo.PREF_PERCENT, pct);
		mu.loadPrefs();
		close(imp);
	}

	/** A virtual stack created by a command is closed by undo without being loaded. */
	static void testCreatedVirtualStack() throws Exception {
		java.io.File dir = java.nio.file.Files.createTempDirectory("multiundo-seq").toFile();
		for (int i = 0; i < 4; i++)
			IJ.saveAsTiff(IJ.createImage("q" + i, "8-bit random", 100, 100, 1), new java.io.File(dir, "q" + i + ".tif").getPath());
		ImagePlus a = show(IJ.createImage("seqbase", "8-bit random", 50, 50, 1));
		long used0 = MultiUndo.getInstance().usedBytes();
		// A macro step on 'seqbase' that also opens a virtual stack.
		runInThread("Run$_macro-seq", a, () -> IJ.runMacro(
			"run('Invert'); File.openSequence('" + dir.getPath().replace("\\", "/") + "/', 'virtual');"));
		ImagePlus v = WindowManager.getCurrentImage();
		boolean virtual = v != null && v != a && v.getStack().isVirtual();
		check("created virtual: virtual stack opened by the step", virtual);
		if (virtual) {
			cmd(v, "Undo", "");
			check("created virtual: undo closed it", WindowManager.getImage(v.getID()) == null);
			check("created virtual: nothing loaded for redo (" + MultiUndo.mb(MultiUndo.getInstance().usedBytes() - used0) + ")",
				MultiUndo.getInstance().usedBytes() - used0 < 100 * 1024);
		}
		close(a);
		for (java.io.File f : dir.listFiles()) f.delete();
		dir.delete();
	}

	// ------------------------------------------------- light steps, memory, event thread

	/** Selection commands are light undo steps, in order with pixel steps. */
	static void testSelectionUndo() throws Exception {
		MultiUndo mu = MultiUndo.getInstance();
		ImagePlus imp = show(IJ.createImage("sel", "8-bit random", 200, 200, 1));
		String s0 = hash(imp);
		cmd(imp, "Gaussian Blur...", "sigma=2");
		String s1 = hash(imp);
		imp.setRoi(new ij.gui.Roi(50, 50, 40, 40));
		long snaps = mu.snapshotsTaken;
		int n = mu.undoCount(imp.getID());
		cmd(imp, "Enlarge...", "enlarge=10 pixel");
		java.awt.Rectangle big = imp.getRoi() == null ? null : imp.getRoi().getBounds();
		check("selection: enlarged (" + big + ")", big != null && big.width == 60);
		check("selection: one more undo step, no pixel copy",
			mu.undoCount(imp.getID()) == n + 1 && mu.snapshotsTaken == snaps);
		cmd(imp, "Undo", "");
		java.awt.Rectangle r = imp.getRoi() == null ? null : imp.getRoi().getBounds();
		check("selection: undo restores the selection (" + r + ")", r != null && r.width == 40 && hash(imp).equals(s1));
		cmd(imp, "Undo", "");
		check("selection: second undo removes the blur", hash(imp).equals(s0));
		cmd(imp, "Redo", "");
		check("selection: redo blur", hash(imp).equals(s1));
		cmd(imp, "Redo", "");
		r = imp.getRoi() == null ? null : imp.getRoi().getBounds();
		check("selection: redo enlarge (" + r + ")", r != null && r.width == 60);
		close(imp);
	}

	/** "Add Selection" is undone by our history; ImageJ's own undo does not remove older overlay elements later. */
	static void testOverlayUndo() throws Exception {
		ImagePlus imp = show(IJ.createImage("ovl", "8-bit black", 200, 200, 1));
		ij.gui.Overlay o = new ij.gui.Overlay(new ij.gui.Roi(10, 10, 20, 20));
		imp.setOverlay(o);
		imp.setRoi(new ij.gui.OvalRoi(80, 80, 50, 50));
		cmd(imp, "Add Selection...", "");
		check("overlay: element added", imp.getOverlay() != null && imp.getOverlay().size() == 2);
		cmd(imp, "Undo", "");
		check("overlay: undo removes it", imp.getOverlay() != null && imp.getOverlay().size() == 1);
		cmd(imp, "Redo", "");
		check("overlay: redo adds it again", imp.getOverlay() != null && imp.getOverlay().size() == 2);
		cmd(imp, "Undo", "");
		cmd(imp, "Undo", ""); // nothing left in our history: ImageJ's own undo must not remove the older element
		check("overlay: older element stays (" + (imp.getOverlay() == null ? 0 : imp.getOverlay().size()) + ")",
			imp.getOverlay() != null && imp.getOverlay().size() == 1);
		close(imp);
	}

	/** LUT commands are undoable. */
	static void testLutUndo() throws Exception {
		ImagePlus imp = show(IJ.createImage("lut", "8-bit ramp", 256, 50, 1));
		byte[] l0 = imp.getProcessor().getLut().getBytes();
		cmd(imp, "Fire", "");
		check("lut: Fire applied", !java.util.Arrays.equals(imp.getProcessor().getLut().getBytes(), l0));
		cmd(imp, "Undo", "");
		check("lut: undo restores the grey LUT", java.util.Arrays.equals(imp.getProcessor().getLut().getBytes(), l0));
		close(imp);
	}

	/** A read-only command takes no copy and leaves the history as it was. */
	static void testLightCommandNoCopy() throws Exception {
		MultiUndo mu = MultiUndo.getInstance();
		ImagePlus imp = show(IJ.createImage("ro", "8-bit random", 300, 300, 1));
		String s0 = hash(imp);
		cmd(imp, "Gaussian Blur...", "sigma=2");
		long snaps = mu.snapshotsTaken;
		int n = mu.undoCount(imp.getID());
		cmd(imp, "Find Maxima...", "prominence=10 output=Count");
		// Its count goes to the Results table: that (only) is an undo step of its own.
		int extra = mu.undoCount(imp.getID()) - n;
		check("read-only: no copy, at most a Results step (" + (mu.snapshotsTaken - snaps) + " copies, " + extra + " steps)",
			mu.snapshotsTaken == snaps && extra >= 0 && extra <= 1);
		for (int k = 0; k < extra; k++) cmd(imp, "Undo", "");
		cmd(imp, "Undo", "");
		check("read-only: undo still removes the blur", hash(imp).equals(s0));
		close(imp);
	}

	/** A command wrongly listed as read-only that changes pixels: ImageJ's undo takes it, then our history. */
	static void testLightSafetyNet() throws Exception {
		MultiUndo.extraLight.add("Invert");
		try {
			ImagePlus imp = show(IJ.createImage("net", "8-bit black", 100, 100, 1));
			cmd(imp, "Add...", "value=50");
			String s1 = hash(imp);
			cmd(imp, "Invert", "");
			check("net: inverted", !hash(imp).equals(s1));
			cmd(imp, "Undo", "");
			check("net: first undo is ImageJ's (Invert gone)", hash(imp).equals(s1));
			cmd(imp, "Undo", "");
			check("net: second undo is ours (Add gone)", imp.getProcessor().getStatistics().max == 0);
			close(imp);
		} finally {
			MultiUndo.extraLight.remove("Invert");
		}
	}

	/** Snapshots the GC released: the history shrinks consistently, nothing breaks. */
	static void testReleasedSnapshots() throws Exception {
		MultiUndo mu = MultiUndo.getInstance();
		ImagePlus imp = show(IJ.createImage("rel", "8-bit black", 200, 200, 1));
		long used0 = mu.usedBytes();
		cmd(imp, "Add...", "value=10");
		cmd(imp, "Add...", "value=20");
		cmd(imp, "Add...", "value=30");
		check("released: three steps", mu.undoCount(imp.getID()) == 3);
		mu.releaseForTest(imp.getID(), 1); // the middle one
		long usedAfter = mu.usedBytes(); // lets the plugin notice the release
		check("released: only the newest step is left (" + mu.undoCount(imp.getID()) + ")",
			usedAfter - used0 == 200 * 200 && mu.undoCount(imp.getID()) == 1);
		cmd(imp, "Undo", "");
		check("released: undo of the newest works", imp.getProcessor().get(5, 5) == 30);
		cmd(imp, "Undo", "");
		check("released: nothing more to undo, image unchanged", imp.getProcessor().get(5, 5) == 30);
		cmd(imp, "Redo", "");
		mu.releaseForTest(imp.getID(), 0); // the newest: held strongly, the GC cannot take it
		check("released: the newest step is held (" + mu.undoCount(imp.getID()) + ")", mu.undoCount(imp.getID()) == 1);
		cmd(imp, "Undo", "");
		check("released: so its undo still works", imp.getProcessor().get(5, 5) == 30);
		close(imp);
	}

	/** IJ.run() from a button of a plugin window: the command runs on the event thread. */
	static void testEdtCommands() throws Exception {
		MultiUndo mu = MultiUndo.getInstance();
		ImagePlus imp = show(IJ.createImage("edt", "8-bit random", 200, 200, 1));
		String s0 = hash(imp);
		java.awt.EventQueue.invokeAndWait(() -> IJ.run(imp, "Invert", ""));
		Thread.sleep(500);
		String s1 = hash(imp);
		check("edt: invert recorded", mu.undoCount(imp.getID()) == 1 && !s1.equals(s0));
		imp.setRoi(new ij.gui.Roi(50, 50, 40, 40));
		java.awt.EventQueue.invokeAndWait(() -> IJ.run(imp, "Enlarge...", "enlarge=10 pixel"));
		Thread.sleep(500);
		java.awt.EventQueue.invokeAndWait(() -> { });
		check("edt: enlarge recorded as a step", mu.undoCount(imp.getID()) == 2);
		cmd(imp, "Undo", "");
		java.awt.Rectangle r = imp.getRoi() == null ? null : imp.getRoi().getBounds();
		check("edt: undo restores the selection (" + r + ")", r != null && r.width == 40 && hash(imp).equals(s1));
		cmd(imp, "Undo", "");
		check("edt: second undo reaches the invert", hash(imp).equals(s0));
		// a measurement on the event thread leaves no step behind
		java.awt.EventQueue.invokeAndWait(() -> IJ.run(imp, "Measure", ""));
		Thread.sleep(500);
		java.awt.EventQueue.invokeAndWait(() -> { });
		cmd(imp, "Redo", "");
		check("edt: redo still possible after a measurement", hash(imp).equals(s1));
		ij.measure.ResultsTable.getResultsTable().reset();
		Thread.sleep(1200); // past the grace period after Redo
		MultiUndo.getInstance().pollTables(); // the reset is seen while this image is still current (not the next test's)
		java.awt.Window rw = WindowManager.getWindow("Results");
		if (rw != null) java.awt.EventQueue.invokeAndWait(rw::dispose);
		close(imp);
	}

	/** Too little free heap: our own oldest history goes first, the new step is still recorded. */
	static void testHeapGuard() throws Exception {
		MultiUndo mu = MultiUndo.getInstance();
		ImagePlus imp = show(IJ.createImage("heap", "8-bit black", 1000, 1000, 1));
		cmd(imp, "Add...", "value=1");
		cmd(imp, "Add...", "value=2");
		cmd(imp, "Add...", "value=3");
		check("heap: three steps", mu.undoCount(imp.getID()) == 3);
		long used = mu.usedBytes();
		double disk0 = Prefs.get(MultiUndo.PREF_DISK_GB, 20);
		Prefs.set(MultiUndo.PREF_DISK_GB, 0); // the drop path (with a disk, old steps move there: testDiskSpill)
		mu.loadPrefs();
		try {
			// room for our history plus one more megabyte (beyond the reserve), not for another snapshot on top
			MultiUndo.testAvailable = MultiUndo.reserveBytes() + used + 500_000;
			cmd(imp, "Add...", "value=4");
			check("heap: new step recorded, oldest dropped (" + mu.undoCount(imp.getID()) + ")",
				mu.undoCount(imp.getID()) == 3);
			MultiUndo.testAvailable = MultiUndo.reserveBytes() + 500_000 - mu.usedBytes() - 2_000_000;
			cmd(imp, "Add...", "value=5");
			check("heap: no room at all -> not recorded, history cleared", mu.undoCount(imp.getID()) == 0);
		} finally {
			MultiUndo.testAvailable = -1;
			Prefs.set(MultiUndo.PREF_DISK_GB, disk0);
			mu.loadPrefs();
		}
		cmd(imp, "Undo", "");
		check("heap: ImageJ's own undo still takes the last step back", imp.getProcessor().get(5, 5) == 10);
		close(imp);
	}

	static void testFlattenNotLight() throws Exception {
		check("flatten: not light", !MultiUndo.isLight("Flatten"));
		check("flatten: add selection is light", MultiUndo.isLight("Add Selection..."));
		check("analyze particles: light (checksum covers in situ)", MultiUndo.isLight("Analyze Particles..."));
	}

	static void testDepthLimit() throws Exception {
		MultiUndo mu = MultiUndo.getInstance();
		int old = MultiUndo.maxDepth;
		ImagePlus imp = show(IJ.createImage("depth", "8-bit black", 100, 100, 1));
		try {
			MultiUndo.maxDepth = 3;
			for (int i = 1; i <= 5; i++) cmd(imp, "Add...", "value=1");
			check("depth: capped at 3 (" + mu.undoCount(imp.getID()) + ")", mu.undoCount(imp.getID()) == 3);
			for (int i = 0; i < 3; i++) cmd(imp, "Undo", "");
			check("depth: oldest kept state reached (" + imp.getProcessor().get(5, 5) + ")", imp.getProcessor().get(5, 5) == 2);
		} finally {
			MultiUndo.maxDepth = old;
		}
		close(imp);
	}

	/** A thread that runs a command and then stays alive: Cmd+Z is ImageJ's meanwhile, not blocked. */
	static void testLongLivedThread() throws Exception {
		MultiUndo mu = MultiUndo.getInstance();
		ImagePlus imp = show(IJ.createImage("long", "8-bit black", 100, 100, 1));
		Thread t = new Thread(() -> {
			IJ.run(imp, "Add...", "value=7");
			try { Thread.sleep(6000); } catch (InterruptedException ignored) { }
		}, "long-lived");
		t.start();
		Thread.sleep(1500);
		check("long thread: command ran", imp.getProcessor().get(5, 5) == 7);
		cmd(imp, "Undo", "");
		check("long thread: Cmd+Z undoes it meanwhile (" + imp.getProcessor().get(5, 5) + ")", imp.getProcessor().get(5, 5) == 0);
		t.join(10000);
		Thread.sleep(500);
		check("long thread: no stale step left (" + mu.undoCount(imp.getID()) + ")", mu.undoCount(imp.getID()) == 0);
		close(imp);
	}

	/** Filter, then a selection step on top: the filter's copy must still be held. */
	static void testHoldUnderLightStep() throws Exception {
		MultiUndo mu = MultiUndo.getInstance();
		ImagePlus imp = show(IJ.createImage("holdlight", "8-bit black", 100, 100, 1));
		cmd(imp, "Add...", "value=9");
		imp.setRoi(new ij.gui.Roi(20, 20, 30, 30));
		cmd(imp, "Enlarge...", "enlarge=5 pixel");
		mu.releaseForTest(imp.getID(), 1); // the Add step, below the selection step
		check("hold light: both steps kept (" + mu.undoCount(imp.getID()) + ")", mu.undoCount(imp.getID()) == 2);
		cmd(imp, "Undo", "");
		cmd(imp, "Undo", "");
		check("hold light: the filter is undone", imp.getProcessor().get(5, 5) == 0);
		close(imp);
	}

	/** A command with a dialog, started from a button (event thread). */
	static void testEdtDialogCommand() throws Exception {
		MultiUndo mu = MultiUndo.getInstance();
		ImagePlus imp = show(IJ.createImage("edtdlg", "8-bit random", 100, 100, 1));
		String s0 = hash(imp);
		java.awt.EventQueue.invokeLater(() -> IJ.run(imp, "Add...", ""));
		java.awt.Button ok = null;
		for (int i = 0; i < 50 && ok == null; i++) {
			Thread.sleep(100);
			for (java.awt.Window w : java.awt.Window.getWindows())
				if (w instanceof java.awt.Dialog && w.isVisible() && ((java.awt.Dialog) w).getTitle().startsWith("Add"))
					ok = findButton(w, "  OK  ") != null ? findButton(w, "  OK  ") : findButton(w, "OK");
		}
		check("edt dialog: dialog shown", ok != null);
		if (ok == null) { closeDialogs(); close(imp); return; }
		Thread.sleep(1500); // longer than the grace period, while the dialog is open
		check("edt dialog: step still running, nothing recorded yet", mu.undoCount(imp.getID()) <= 1);
		java.awt.Toolkit.getDefaultToolkit().getSystemEventQueue().postEvent(
			new java.awt.event.ActionEvent(ok, java.awt.event.ActionEvent.ACTION_PERFORMED, ok.getLabel()));
		Thread.sleep(1500);
		java.awt.EventQueue.invokeAndWait(() -> { });
		check("edt dialog: one step (" + mu.undoCount(imp.getID()) + ")", mu.undoCount(imp.getID()) == 1 && !hash(imp).equals(s0));
		cmd(imp, "Undo", "");
		check("edt dialog: one undo restores", hash(imp).equals(s0));
		close(imp);
	}

	/** Split Channels from a button: undo re-opens the composite. */
	static void testEdtSplitChannels() throws Exception {
		ImagePlus ci = show(IJ.createImage("edtsplit", "8-bit random", 64, 64, 3, 1, 1));
		int before = WindowManager.getImageCount();
		java.awt.EventQueue.invokeAndWait(() -> IJ.run(ci, "Split Channels", ""));
		Thread.sleep(1000);
		java.awt.EventQueue.invokeAndWait(() -> { });
		check("edt split: three channels", WindowManager.getImageCount() == before + 2);
		ImagePlus c1 = WindowManager.getCurrentImage();
		cmd(c1, "Undo", "");
		Thread.sleep(500);
		ImagePlus back = WindowManager.getImage("edtsplit");
		check("edt split: undo re-opens the composite (" + WindowManager.getImageCount() + ")",
			back != null && WindowManager.getImageCount() == before);
		if (back != null) close(back);
	}

	/** Images to Stack closes its sources without a copy: no undo step, the stack is never closed. */
	static void testImagesToStack() throws Exception {
		MultiUndo mu = MultiUndo.getInstance();
		ImagePlus a = show(IJ.createImage("its_a", "8-bit black", 50, 50, 1));
		ImagePlus b = show(IJ.createImage("its_b", "8-bit black", 50, 50, 1));
		ImagePlus c = show(IJ.createImage("its_c", "8-bit black", 50, 50, 1));
		cmd(c, "Images to Stack", "use");
		ImagePlus st = WindowManager.getCurrentImage();
		check("images to stack: stack made", st != null && st.getStackSize() >= 3);
		check("images to stack: not undoable (" + (st == null ? -1 : mu.undoCount(st.getID())) + ")",
			st != null && mu.undoCount(st.getID()) == 0);
		cmd(st, "Undo", "");
		check("images to stack: the stack stays open", st != null && WindowManager.getImage(st.getID()) != null);
		if (st != null) close(st);
		for (ImagePlus x : new ImagePlus[] {a, b, c}) if (WindowManager.getImage(x.getID()) != null) close(x);
	}

	static void testDisabled() throws Exception {
		MultiUndo mu = MultiUndo.getInstance();
		ImagePlus imp = show(IJ.createImage("dis", "16-bit ramp", 100, 100, 1));
		cmd(imp, "Add...", "value=5");
		try {
			mu.setEnabled(false);
			check("disabled: memory freed", mu.usedBytes() == 0 && mu.heldForTest() == 0);
			imp.setDisplayRange(10, 2000);
			imp.updateAndDraw();
			java.awt.EventQueue.invokeAndWait(() -> { });
			Thread.sleep(300);
			check("disabled: display change records nothing", mu.undoCount(imp.getID()) == 0);
		} finally {
			mu.setEnabled(true);
		}
		close(imp);
	}

	static void testMarkersBounded() throws Exception {
		MultiUndo mu = MultiUndo.getInstance();
		ImagePlus imp = show(IJ.createImage("mark", "8-bit black", 50, 50, 1));
		runInThread("measures", imp, () -> { for (int i = 0; i < 300; i++) IJ.run(imp, "Measure", ""); });
		Thread.sleep(1200);
		cmd(imp, "Measure", "");
		check("markers: bounded (" + mu.recentForTest() + ")", mu.recentForTest() < 20);
		ij.measure.ResultsTable.getResultsTable().reset();
		Thread.sleep(1200);
		mu.pollTables();
		java.awt.Window rw = WindowManager.getWindow("Results");
		if (rw != null) java.awt.EventQueue.invokeAndWait(rw::dispose);
		close(imp);
	}

	static void testRapidUndo() throws Exception {
		ImagePlus imp = show(IJ.createImage("rapid", "8-bit black", 100, 100, 1));
		for (int i = 0; i < 10; i++) cmd(imp, "Add...", "value=1");
		check("rapid: ten steps", imp.getProcessor().get(5, 5) == 10);
		WindowManager.setCurrentWindow(imp.getWindow());
		for (int i = 0; i < 10; i++) java.awt.EventQueue.invokeLater(() -> IJ.doCommand("Undo"));
		for (int i = 0; i < 100 && imp.getProcessor().get(5, 5) != 0; i++) Thread.sleep(100);
		MultiUndo.getInstance().awaitRestore(30000);
		Thread.sleep(500);
		check("rapid: back to the start (" + imp.getProcessor().get(5, 5) + ")", imp.getProcessor().get(5, 5) == 0);
		close(imp);
	}

	static void testSliceScrollNotEdit() throws Exception {
		MultiUndo mu = MultiUndo.getInstance();
		ImagePlus imp = show(IJ.createImage("scroll", "8-bit black", 100, 100, 5));
		cmd(imp, "Add...", "value=3 stack");
		java.awt.EventQueue.invokeAndWait(() -> imp.setSlice(3));
		Thread.sleep(300);
		java.awt.EventQueue.invokeAndWait(() -> imp.setSlice(4));
		Thread.sleep(300);
		check("scroll: not an edit", !mu.dirtyForTest(imp.getID()));
		cmd(imp, "Undo", "");
		check("scroll: one undo", imp.getStack().getProcessor(1).get(5, 5) == 0);
		close(imp);
	}

	static void testRenameKept() throws Exception {
		ImagePlus imp = show(IJ.createImage("oldname", "8-bit black", 50, 50, 1));
		cmd(imp, "Add...", "value=1");
		cmd(imp, "Rename...", "title=newname");
		cmd(imp, "Undo", "");
		check("rename: undo keeps the new title (" + imp.getTitle() + ")", "newname".equals(imp.getTitle()));
		close(imp);
	}

	/** Duplicate, close the original, work on the duplicate: Cmd+Z never closes it. */
	static void testDuplicateOriginalClosed() throws Exception {
		ImagePlus a = show(IJ.createImage("origclosed", "8-bit black", 80, 80, 1));
		cmd(a, "Duplicate...", "title=dupkeep");
		ImagePlus d = WindowManager.getImage("dupkeep");
		check("dup closed orig: duplicate made", d != null);
		if (d == null) { close(a); return; }
		close(a);
		cmd(d, "Add...", "value=4");
		for (int i = 0; i < 3; i++) cmd(d, "Undo", "");
		check("dup closed orig: the duplicate stays open", WindowManager.getImage(d.getID()) != null);
		check("dup closed orig: its filter was undone", d.getProcessor().get(5, 5) == 0);
		close(d);
	}

	/** Undoing the creation of a window that still has redo steps is refused, the redo steps stay. */
	static void testCreatedKeepsRedo() throws Exception {
		ImagePlus a = show(IJ.createImage("credo", "8-bit black", 80, 80, 1));
		cmd(a, "Duplicate...", "title=credo-dup");
		ImagePlus d = WindowManager.getImage("credo-dup");
		if (d == null) { check("created redo: duplicate made", false); close(a); return; }
		cmd(d, "Add...", "value=1");
		cmd(d, "Add...", "value=2");
		cmd(d, "Undo", "");
		cmd(d, "Undo", "");
		cmd(d, "Undo", "");
		check("created redo: window not closed while it has redo steps", WindowManager.getImage(d.getID()) != null);
		cmd(d, "Redo", "");
		cmd(d, "Redo", "");
		check("created redo: both filters come back (" + d.getProcessor().get(5, 5) + ")", d.getProcessor().get(5, 5) == 3);
		close(d);
		close(a);
	}

	/** Importing while another image is active: no copy of that image, Cmd+Z does not close the import. */
	static void testImportNotRecorded() throws Exception {
		MultiUndo mu = MultiUndo.getInstance();
		java.io.File dir = java.nio.file.Files.createTempDirectory("multiundo-imp").toFile();
		for (int i = 0; i < 3; i++)
			IJ.saveAsTiff(IJ.createImage("i" + i, "8-bit random", 60, 60, 1), new java.io.File(dir, "i" + i + ".tif").getPath());
		ImagePlus a = show(IJ.createImage("impbase", "8-bit black", 60, 60, 1));
		long snaps = mu.snapshotsTaken;
		int n = mu.undoCount(a.getID());
		cmd(a, "Image Sequence...", "dir=[" + dir.getPath() + "] sort");
		ImagePlus seq = WindowManager.getCurrentImage();
		check("import: sequence opened", seq != null && seq != a && seq.getStackSize() == 3);
		check("import: no copy of the active image, no step", mu.snapshotsTaken == snaps && mu.undoCount(a.getID()) == n);
		if (seq != null && seq != a) {
			cmd(seq, "Undo", "");
			check("import: Cmd+Z does not close the import", WindowManager.getImage(seq.getID()) != null);
			close(seq);
		}
		close(a);
		for (java.io.File f : dir.listFiles()) f.delete();
		dir.delete();
	}

	/** Switched off, image opened, switched on, a macro works on it: Undo must not close it. */
	static void testReenableMacroImage() throws Exception {
		MultiUndo mu = MultiUndo.getInstance();
		mu.setEnabled(false);
		ImagePlus a = show(IJ.createImage("reenable", "8-bit black", 60, 60, 1));
		mu.setEnabled(true);
		runInThread("Run$_macro-reenable", a, () -> IJ.runMacro("run('Add...', 'value=6'); run('Add...', 'value=1');"));
		check("re-enable: macro ran", a.getProcessor().get(5, 5) == 7);
		cmd(a, "Undo", "");
		check("re-enable: the image stays open", WindowManager.getImage(a.getID()) != null);
		check("re-enable: the macro is undone (" + a.getProcessor().get(5, 5) + ")", a.getProcessor().get(5, 5) == 0);
		close(a);
	}

	/** Images above the per-image limit: no copy, ImageJ's own undo stays. */
	static void testPerImageLimit() throws Exception {
		MultiUndo mu = MultiUndo.getInstance();
		double old = ij.Prefs.get(MultiUndo.PREF_MAX_IMAGE_MB, 2048);
		ImagePlus a = show(IJ.createImage("bigcap", "8-bit black", 1500, 1500, 1)); // about 2.1 MB
		try {
			ij.Prefs.set(MultiUndo.PREF_MAX_IMAGE_MB, 1);
			mu.loadPrefs();
			long snaps = mu.snapshotsTaken;
			cmd(a, "Add...", "value=8");
			check("per-image limit: no copy taken", mu.snapshotsTaken == snaps && mu.undoCount(a.getID()) == 0);
			cmd(a, "Undo", "");
			check("per-image limit: ImageJ's own undo works", a.getProcessor().get(5, 5) == 0);
			check("per-image limit: reason shown", mu.lastNotice().contains("per-image"));
		} finally {
			ij.Prefs.set(MultiUndo.PREF_MAX_IMAGE_MB, old);
			mu.loadPrefs();
		}
		close(a);
	}

	/** Switched off while a macro runs: nothing comes back afterwards. */
	static void testDisableWhileRunning() throws Exception {
		MultiUndo mu = MultiUndo.getInstance();
		ImagePlus a = show(IJ.createImage("disrun", "8-bit black", 60, 60, 1));
		Thread t = new Thread(() -> IJ.runMacro("run('Add...', 'value=1'); wait(1500); run('Add...', 'value=1');"), "Run$_macro-disrun");
		WindowManager.setTempCurrentImage(t, a);
		t.start();
		Thread.sleep(500);
		mu.setEnabled(false);
		t.join(10000);
		Thread.sleep(800);
		check("disable running: nothing recorded, no memory (" + mu.usedBytes() + ")",
			mu.undoCount(a.getID()) == 0 && mu.usedBytes() == 0);
		mu.setEnabled(true);
		close(a);
	}

	/** An image the user opens while a macro waits must never be claimed (and closed) by the macro's step. */
	static void testOpenDuringMacro() throws Exception {
		MultiUndo mu = MultiUndo.getInstance();
		ImagePlus a = show(IJ.createImage("macroA", "8-bit black", 60, 60, 1));
		Thread t = new Thread(() -> IJ.runMacro("run('Add...', 'value=5'); wait(2500);"), "Run$_macro-wait");
		WindowManager.setTempCurrentImage(t, a);
		t.start();
		Thread.sleep(800);
		// the user opens an image meanwhile (File > Open runs as a command of its own)
		ImagePlus[] x = new ImagePlus[1];
		runInThread("Open", null, () -> {
			new Executer("Blobs").run(); // a menu command that opens an image
		});
		Thread.sleep(300);
		x[0] = WindowManager.getCurrentImage();
		boolean opened = x[0] != null && x[0] != a;
		check("open during macro: image opened", opened);
		t.join(10000);
		Thread.sleep(800);
		if (opened) {
			check("open during macro: not attributed (" + mu.undoCount(x[0].getID()) + ")", mu.undoCount(x[0].getID()) == 0);
			cmd(x[0], "Invert", "");
			cmd(x[0], "Undo", "");
			cmd(x[0], "Undo", "");
			check("open during macro: Cmd+Z never closes it", WindowManager.getImage(x[0].getID()) != null);
			check("open during macro: the macro image is untouched", a.getProcessor().get(5, 5) == 5);
			close(x[0]);
		}
		close(a);
	}

	/** Re-enabling through the Options path (prefs, then setEnabled) also re-seeds the open images. */
	static void testReenableViaPrefs() throws Exception {
		MultiUndo mu = MultiUndo.getInstance();
		mu.setEnabled(false);
		ImagePlus a = show(IJ.createImage("reprefs", "8-bit black", 60, 60, 1));
		ij.Prefs.set(MultiUndo.PREF_ENABLED, true);
		mu.loadPrefs();          // what the Options dialog does first
		mu.setEnabled(true);
		runInThread("Run$_macro-reprefs", a, () -> IJ.runMacro("run('Add...', 'value=3');"));
		check("re-enable via prefs: step recorded", mu.undoCount(a.getID()) == 1);
		cmd(a, "Undo", "");
		check("re-enable via prefs: image open and undone", WindowManager.getImage(a.getID()) != null && a.getProcessor().get(5, 5) == 0);
		close(a);
	}

	/** A re-opened original keeps its unsaved flag (closing it asks to save). */
	static void testReopenedKeepsChanges() throws Exception {
		ImagePlus ci = show(IJ.createImage("chg", "8-bit random", 64, 64, 3, 1, 1));
		ci.changes = true;
		cmd(ci, "Split Channels", "");
		ImagePlus c1 = WindowManager.getCurrentImage();
		cmd(c1, "Undo", "");
		Thread.sleep(300);
		ImagePlus back = WindowManager.getImage("chg");
		check("re-opened: unsaved flag kept", back != null && back.changes);
		if (back != null) close(back);
	}

	/** A plot window made by a command is never closed by Undo (it would come back as a picture). */
	static void testPlotNotClosed() throws Exception {
		ImagePlus a = show(IJ.createImage("plotsrc", "8-bit ramp", 100, 100, 1));
		a.setRoi(new ij.gui.Line(10, 50, 90, 50));
		int n0 = WindowManager.getImageCount();
		cmd(a, "Plot Profile", "");
		ImagePlus p = WindowManager.getCurrentImage();
		boolean isPlot = p != null && p != a && p.getProperty(ij.gui.Plot.PROPERTY_KEY) != null;
		check("plot: plot window opened", isPlot);
		if (isPlot) {
			cmd(p, "Undo", "");
			check("plot: still open after Cmd+Z", WindowManager.getImage(p.getID()) != null);
			close(p);
		}
		close(a);
	}

	/** Undo on an image another thread is still working on is refused, nothing is restored over it. */
	static void testLockedImage() throws Exception {
		MultiUndo mu = MultiUndo.getInstance();
		ImagePlus a = show(IJ.createImage("locked", "8-bit black", 60, 60, 1));
		cmd(a, "Add...", "value=2");
		Thread holder = new Thread(() -> {
			a.lock();
			new Executer("Measure").run(); // a menu command of this thread, still working on the image
			try { Thread.sleep(2000); } catch (InterruptedException ignored) { }
			a.unlock();
		}, "lock holder");
		WindowManager.setTempCurrentImage(holder, a);
		holder.start();
		Thread.sleep(300);
		cmd(a, "Undo", "");
		check("locked: undo refused while locked", a.getProcessor().get(5, 5) == 2 && mu.undoCount(a.getID()) == 1);
		holder.join(5000);
		Thread.sleep(800);
		if (mu.undoCount(a.getID()) == 2) cmd(a, "Undo", ""); // the measurement is a step of its own
		cmd(a, "Undo", "");
		check("locked: undo works afterwards", a.getProcessor().get(5, 5) == 0);
		close(a);
	}

	/** Interactive Edit > Paste: one Cmd+Z removes it, floating or committed (as in plain ImageJ). */
	static void testPaste() throws Exception {
		for (int commit = 0; commit < 2; commit++) {
			String tag = commit == 0 ? "paste floating" : "paste committed";
			ImagePlus a = show(IJ.createImage("paste" + commit, "8-bit ramp", 200, 200, 1));
			String sStart = hash(a);
			cmd(a, "Add...", "value=3"); // an earlier step, which must survive
			String s0 = hash(a);
			a.setRoi(new ij.gui.Roi(0, 0, 30, 30));
			cmd(a, "Copy", "");
			a.setRoi(new ij.gui.Roi(150, 150, 30, 30));
			WindowManager.setCurrentWindow(a.getWindow());
			java.awt.EventQueue.invokeAndWait(() -> IJ.doCommand("Paste"));
			Thread.sleep(1500);
			java.awt.EventQueue.invokeAndWait(() -> { });
			if (commit == 1) {
				java.awt.EventQueue.invokeAndWait(a::deleteRoi);
				Thread.sleep(500);
			}
			check(tag + ": pasted", !hash(a).equals(s0) || a.getRoi() != null);
			cmd(a, "Undo", "");
			Thread.sleep(300);
			check(tag + ": one Cmd+Z restores the pre-paste pixels", hash(a).equals(s0));
			cmd(a, "Undo", "");
			check(tag + ": the earlier step is still undoable", hash(a).equals(sStart));
			close(a);
		}
	}

	/** A playing stack animation (a never-ending command) must not stop new windows being undoable. */
	static void testAnimationRunning() throws Exception {
		ImagePlus st = show(IJ.createImage("anim", "8-bit random", 80, 80, 5));
		Thread anim = new Thread(() -> new Executer("Start Animation [\\]").run(), "animation");
		WindowManager.setTempCurrentImage(anim, st);
		anim.start();
		Thread.sleep(1000);
		ImagePlus a = show(IJ.createImage("animother", "8-bit black", 60, 60, 1));
		cmd(a, "Duplicate...", "title=animdup");
		ImagePlus d = WindowManager.getImage("animdup");
		check("animation: duplicate made", d != null);
		if (d != null) {
			cmd(d, "Undo", "");
			Thread.sleep(300);
			check("animation: Cmd+Z closes the duplicate while the animation plays", WindowManager.getImage(d.getID()) == null);
			if (WindowManager.getImage(d.getID()) != null) close(d);
		}
		java.awt.EventQueue.invokeAndWait(() -> { if (st.getWindow() instanceof ij.gui.StackWindow) ((ij.gui.StackWindow) st.getWindow()).setAnimate(false); });
		anim.join(5000);
		close(a);
		close(st);
	}

	/** Make Composite on an image opened from a file: undoable (the composite carries the same file info). */
	static void testMakeCompositeFromFile() throws Exception {
		java.io.File dir = java.nio.file.Files.createTempDirectory("multiundo-mc").toFile();
		java.io.File f = new java.io.File(dir, "three.tif");
		ImagePlus src = IJ.createImage("three", "8-bit random", 64, 64, 3);
		src.setDimensions(3, 1, 1);
		IJ.saveAsTiff(src, f.getPath());
		ImagePlus imp = IJ.openImage(f.getPath());
		if (imp.isComposite()) { // ImageJ may open it as a composite already: make it a plain stack
			ImagePlus plain = new ImagePlus("three.tif", imp.getStack());
			plain.setFileInfo(imp.getOriginalFileInfo());
			imp = plain;
		}
		show(imp);
		int id0 = imp.getID();
		cmd(imp, "Make Composite", "display=Composite");
		ImagePlus comp = WindowManager.getCurrentImage();
		boolean made = comp != null && comp.isComposite();
		check("make composite: composite shown", made);
		if (made) {
			cmd(comp, "Undo", "");
			Thread.sleep(500);
			ImagePlus back = WindowManager.getCurrentImage();
			check("make composite: undo brings the plain stack back", back != null && !back.isComposite() && back.getStackSize() == 3);
			if (back != null) close(back);
			if (WindowManager.getImage(comp.getID()) != null) close(comp);
		}
		if (WindowManager.getImage(id0) != null) close(WindowManager.getImage(id0));
		f.delete();
		dir.delete();
	}

	/** Older steps move to disk when the memory limit is reached, and come back from there. */
	static void testDiskSpill() throws Exception {
		MultiUndo mu = MultiUndo.getInstance();
		long d0 = mu.diskBytes();
		ImagePlus a = show(IJ.createImage("diskspill", "8-bit random", 2000, 2000, 5)); // 20 MB
		try {
			MultiUndo.testLimit = 45L << 20; // two snapshots fit in memory
			String[] h = new String[6];
			h[0] = hash(a);
			int sp0 = mu.spilled;
			for (int i = 1; i <= 5; i++) {
				cmd(a, "Add...", "value=1 stack");
				h[i] = hash(a);
			}
			check("disk: older steps moved to disk (" + (mu.spilled - sp0) + ")", mu.spilled > sp0 && mu.diskBytes() > d0);
			check("disk: all five steps kept", mu.undoCount(a.getID()) == 5);
			check("disk: memory stays under the limit", mu.usedBytes() <= MultiUndo.testLimit);
			boolean ok = true;
			for (int i = 4; i >= 0; i--) {
				cmd(a, "Undo", "");
				ok &= hash(a).equals(h[i]);
			}
			check("disk: undo through steps on disk restores every state", ok);
			cmd(a, "Redo", "");
			check("disk: redo", hash(a).equals(h[1]));
		} finally {
			MultiUndo.testLimit = -1;
		}
		close(a);
		Thread.sleep(300);
		check("disk: its files deleted with the image (" + MultiUndo.mb(mu.diskBytes()) + " left)", mu.diskBytes() < d0 + (1L << 20));
	}

	/** The start-up cleanup never follows a link named like a session folder, and the folder is private. */
	static void testDiskCleanupSafe() throws Exception {
		java.nio.file.Path victim = java.nio.file.Files.createTempDirectory("multiundo-victim");
		java.nio.file.Path keep = java.nio.file.Files.write(victim.resolve("keep.txt"), new byte[] { 1, 2, 3 });
		java.io.File root = DiskStore.cleanStaleForTest();
		java.nio.file.Path link = root.toPath().resolve("session-link-test");
		java.nio.file.Path stale = root.toPath().resolve("session-stale-test");
		try {
			java.nio.file.Files.createDirectory(stale);
			java.nio.file.Files.write(stale.resolve("s1.raw"), new byte[] { 0 });
			try {
				java.nio.file.Files.createSymbolicLink(link, victim);
				java.nio.file.Files.createSymbolicLink(stale.resolve("inner-link"), victim);
			} catch (java.io.IOException | UnsupportedOperationException e) {
				info("disk cleanup: symbolic links not available here, link checks skipped");
			}
			long old = System.currentTimeMillis() - 3_600_000;
			victim.toFile().setLastModified(old);
			stale.toFile().setLastModified(old);
			DiskStore.cleanStaleForTest();
			check("disk cleanup: a linked folder is not followed", java.nio.file.Files.exists(keep));
			check("disk cleanup: a stale session folder is deleted", !java.nio.file.Files.exists(stale));
			if (root.toPath().getFileSystem().supportedFileAttributeViews().contains("posix"))
				check("disk cleanup: folder only for its owner", java.nio.file.attribute.PosixFilePermissions.toString(
					java.nio.file.Files.getPosixFilePermissions(root.toPath())).equals("rwx------"));
		} finally {
			java.nio.file.Files.deleteIfExists(link);
			java.nio.file.Files.deleteIfExists(stale.resolve("inner-link"));
			java.nio.file.Files.deleteIfExists(stale.resolve("s1.raw"));
			java.nio.file.Files.deleteIfExists(stale);
			java.nio.file.Files.deleteIfExists(keep);
			java.nio.file.Files.deleteIfExists(victim);
		}
	}

	/** With the disk switched off, the oldest steps are dropped as before. */
	static void testDiskOff() throws Exception {
		MultiUndo mu = MultiUndo.getInstance();
		double old = Prefs.get(MultiUndo.PREF_DISK_GB, 20);
		ImagePlus a = show(IJ.createImage("diskoff", "8-bit random", 2000, 2000, 5));
		try {
			Prefs.set(MultiUndo.PREF_DISK_GB, 0);
			mu.loadPrefs();
			MultiUndo.testLimit = 45L << 20;
			int sp0 = mu.spilled;
			for (int i = 1; i <= 4; i++) cmd(a, "Add...", "value=1 stack");
			check("disk off: nothing written", mu.spilled == sp0);
			check("disk off: oldest steps dropped (" + mu.undoCount(a.getID()) + ")", mu.undoCount(a.getID()) < 4);
		} finally {
			MultiUndo.testLimit = -1;
			Prefs.set(MultiUndo.PREF_DISK_GB, old);
			mu.loadPrefs();
		}
		close(a);
	}

	static java.awt.event.MouseEvent mouse(java.awt.Component c, int id, int x, int y) {
		int mods = id == java.awt.event.MouseEvent.MOUSE_RELEASED ? 0 : java.awt.event.InputEvent.BUTTON1_DOWN_MASK;
		return new java.awt.event.MouseEvent(c, id, System.currentTimeMillis(), mods, x, y, 1, false,
			java.awt.event.MouseEvent.BUTTON1);
	}

	static void stroke(ij.gui.ImageCanvas ic, int x0, int y0, int x1, int y1) throws Exception {
		java.awt.EventQueue.invokeAndWait(() -> ic.dispatchEvent(mouse(ic, java.awt.event.MouseEvent.MOUSE_PRESSED, x0, y0)));
		for (int k = 1; k <= 4; k++) {
			final int x = x0 + (x1 - x0) * k / 4, y = y0 + (y1 - y0) * k / 4;
			java.awt.EventQueue.invokeAndWait(() -> ic.dispatchEvent(mouse(ic, java.awt.event.MouseEvent.MOUSE_DRAGGED, x, y)));
			Thread.sleep(20);
		}
		java.awt.EventQueue.invokeAndWait(() -> ic.dispatchEvent(mouse(ic, java.awt.event.MouseEvent.MOUSE_RELEASED, x1, y1)));
		Thread.sleep(MultiUndo.STROKE_QUIET_MS + 900);
		java.awt.EventQueue.invokeAndWait(() -> { });
	}

	/** Pencil strokes (ImageJ's pencil tool) are undo steps; only the painted plane is copied. */
	static void testBrushStroke() throws Exception {
		MultiUndo mu = MultiUndo.getInstance();
		ImagePlus a = show(IJ.createImage("brush", "8-bit black", 160, 160, 3));
		try {
			java.awt.EventQueue.invokeAndWait(() -> {
				new ij.plugin.tool.BrushTool().run("pencil");
				ij.gui.Toolbar.setForegroundColor(java.awt.Color.white);
			});
			WindowManager.setCurrentWindow(a.getWindow());
			a.setSlice(2);
			Thread.sleep(300);
			check("brush: pencil is a paint tool (" + ij.gui.Toolbar.getToolName() + ")", MultiUndo.isPaintTool(ij.gui.Toolbar.getToolName()));
			String s0 = hash(a);
			long snaps = mu.snapshotsTaken;
			ij.gui.ImageCanvas ic = a.getCanvas();
			stroke(ic, 20, 20, 80, 80);
			String s1 = hash(a);
			check("brush: stroke painted", !s1.equals(s0));
			check("brush: stroke is an undo step", mu.undoCount(a.getID()) == 1);
			check("brush: one plane copied", mu.snapshotsTaken == snaps + 1 && mu.usedBytes() < 3 * 160 * 160);
			stroke(ic, 100, 20, 100, 120);
			String s2 = hash(a);
			check("brush: second stroke is a second step", mu.undoCount(a.getID()) == 2 && !s2.equals(s1));
			cmd(a, "Undo", "");
			check("brush: undo removes the second stroke", hash(a).equals(s1));
			cmd(a, "Undo", "");
			check("brush: undo removes the first stroke", hash(a).equals(s0));
			cmd(a, "Redo", "");
			check("brush: redo paints it again", hash(a).equals(s1));
			check("brush: other planes untouched", a.getStack().getProcessor(1).getStatistics().max == 0
				&& a.getStack().getProcessor(3).getStatistics().max == 0);
		} finally {
			IJ.setTool("rectangle");
		}
		close(a);
	}

	/** A ROI Manager change (its own buttons or a command) is undone on the current image. */
	static void testRoiManagerUndo() throws Exception {
		MultiUndo mu = MultiUndo.getInstance();
		ImagePlus a = show(IJ.createImage("rmundo", "8-bit black", 120, 120, 1));
		WindowManager.setCurrentWindow(a.getWindow());
		final ij.plugin.frame.RoiManager[] h = new ij.plugin.frame.RoiManager[1];
		java.awt.EventQueue.invokeAndWait(() -> {
			h[0] = ij.plugin.frame.RoiManager.getRoiManager();
			h[0].reset();
		});
		ij.plugin.frame.RoiManager rm = h[0];
		Thread.sleep(1500);
		int u0 = mu.undoCount(a.getID());
		java.awt.EventQueue.invokeAndWait(() -> rm.addRoi(new Roi(10, 10, 20, 20)));
		Thread.sleep(1500);
		check("roi manager: a change by its buttons is an undo step", mu.undoCount(a.getID()) == u0 + 1 && rm.getCount() == 1);
		cmd(a, "Undo", "");
		Thread.sleep(300);
		check("roi manager: undo removes the ROI", rm.getCount() == 0);
		cmd(a, "Redo", "");
		Thread.sleep(300);
		check("roi manager: redo adds it again", rm.getCount() == 1);
		a.setRoi(new Roi(40, 40, 30, 30));
		cmd(a, "Add to Manager", "");
		check("roi manager: added by command", rm.getCount() == 2);
		cmd(a, "Undo", "");
		Thread.sleep(300);
		check("roi manager: undo of the command", rm.getCount() == 1);
		java.awt.EventQueue.invokeAndWait(() -> {
			rm.reset();
			rm.close();
		});
		Thread.sleep(1200);
		close(a);
	}

	/** Measure adds a row; Cmd+Z removes it again, Redo brings it back. */
	static void testResultsUndo() throws Exception {
		MultiUndo mu = MultiUndo.getInstance();
		ImagePlus a = show(IJ.createImage("rtundo", "8-bit ramp", 120, 120, 1));
		WindowManager.setCurrentWindow(a.getWindow());
		ij.measure.ResultsTable rt = ij.measure.ResultsTable.getResultsTable();
		Thread.sleep(1200);
		int n0 = ij.measure.ResultsTable.getResultsTable().size();
		cmd(a, "Measure", "");
		Thread.sleep(300);
		check("results: measured", ij.measure.ResultsTable.getResultsTable().size() == n0 + 1);
		cmd(a, "Undo", "");
		Thread.sleep(300);
		check("results: undo removes the row", ij.measure.ResultsTable.getResultsTable().size() == n0);
		cmd(a, "Redo", "");
		Thread.sleep(300);
		check("results: redo adds it again", ij.measure.ResultsTable.getResultsTable().size() == n0 + 1);
		cmd(a, "Measure", "");
		cmd(a, "Measure", "");
		cmd(a, "Undo", "");
		Thread.sleep(300);
		check("results: two measurements, one undo", ij.measure.ResultsTable.getResultsTable().size() == n0 + 2);
		check("results: the pixels were never touched", a.getProcessor().get(60, 5) > 0 && mu.undoCount(a.getID()) >= 1);
		close(a);
	}

	/** An image closed by its window's close button can be reopened, with its undo history. */
	static void testReopenClosed() throws Exception {
		MultiUndo mu = MultiUndo.getInstance();
		ImagePlus a = show(IJ.createImage("reopenme", "8-bit ramp", 200, 150, 1));
		String s0 = hash(a);
		cmd(a, "Add...", "value=5");
		String s1 = hash(a);
		a.changes = false;
		int id = a.getID();
		java.awt.Window w = a.getWindow();
		java.awt.EventQueue.invokeAndWait(() -> w.dispatchEvent(new java.awt.event.WindowEvent(w, java.awt.event.WindowEvent.WINDOW_CLOSING)));
		for (int i = 0; i < 50 && WindowManager.getImage(id) != null; i++) Thread.sleep(100);
		Thread.sleep(800);
		java.awt.EventQueue.invokeAndWait(() -> { });
		check("reopen: window closed", !w.isShowing() && a.getWindow() == null);
		check("reopen: kept (" + mu.closedCount() + ")", mu.closedCount() >= 1);
		Thread.sleep(800);
		check("reopen: closed image written to disk", mu.diskBytes() > 0);
		mu.reopenClosed();
		mu.awaitRestore(30000);
		Thread.sleep(800);
		java.awt.EventQueue.invokeAndWait(() -> { });
		ImagePlus b = WindowManager.getImage("reopenme");
		check("reopen: image back with its pixels", b != null && hash(b).equals(s1));
		check("reopen: undo history kept", b != null && mu.undoCount(b.getID()) == 1);
		if (b != null) {
			cmd(b, "Undo", "");
			check("reopen: undo after reopening", hash(b).equals(s0));
			close(b);
		}
	}

	/** A macro that measures again and again: one undo step, not one per table check. */
	static void testMeasuringMacro() throws Exception {
		MultiUndo mu = MultiUndo.getInstance();
		ImagePlus a = show(IJ.createImage("measuremacro", "8-bit black", 100, 100, 1));
		WindowManager.setCurrentWindow(a.getWindow());
		for (int v = 1; v <= 3; v++) cmd(a, "Add...", "value=1");
		Thread.sleep(1200);
		int u0 = mu.undoCount(a.getID());
		int n0 = ij.measure.ResultsTable.getResultsTable().size();
		runInThread("Run$_macro-measure", a, () -> IJ.runMacro(
			"run('Add...', 'value=10'); for (i = 0; i < 45; i++) { run('Measure'); wait(100); }"));
		Thread.sleep(1200);
		int n1 = ij.measure.ResultsTable.getResultsTable().size();
		check("measuring macro: 45 rows", n1 == n0 + 45);
		check("measuring macro: one step (" + (mu.undoCount(a.getID()) - u0) + ")", mu.undoCount(a.getID()) == u0 + 1);
		cmd(a, "Undo", "");
		Thread.sleep(300);
		check("measuring macro: one undo takes back rows and pixels",
			ij.measure.ResultsTable.getResultsTable().size() == n0 && a.getProcessor().get(5, 5) == 3);
		check("measuring macro: older history intact", mu.undoCount(a.getID()) == u0);
		// Only measurements (no pixel command): still one step.
		runInThread("Run$_macro-measure2", a, () -> IJ.runMacro("for (i = 0; i < 30; i++) { run('Measure'); wait(100); }"));
		Thread.sleep(1200);
		check("measuring macro: measure-only macro is one step (" + (mu.undoCount(a.getID()) - u0) + ")",
			mu.undoCount(a.getID()) == u0 + 1);
		cmd(a, "Undo", "");
		Thread.sleep(300);
		check("measuring macro: one undo removes all its rows", ij.measure.ResultsTable.getResultsTable().size() == n0);
		close(a);
	}

	/** Undo/redo put ROIs back exactly (no position from the image in front), several levels deep. */
	static void testRoiRestoreExact() throws Exception {
		MultiUndo mu = MultiUndo.getInstance();
		ImagePlus a = show(IJ.createImage("roiexact", "8-bit black", 120, 120, 1));
		ImagePlus b = show(IJ.createImage("roiexact-hyper", "8-bit black", 120, 120, 3, 4, 1));
		WindowManager.setCurrentWindow(a.getWindow());
		final ij.plugin.frame.RoiManager[] h = new ij.plugin.frame.RoiManager[1];
		java.awt.EventQueue.invokeAndWait(() -> {
			h[0] = ij.plugin.frame.RoiManager.getRoiManager();
			h[0].reset();
		});
		ij.plugin.frame.RoiManager rm = h[0];
		Thread.sleep(1500);
		int u0 = mu.undoCount(a.getID());
		Roi r1 = new Roi(10, 10, 20, 20);
		r1.setName("free one");
		r1.setStrokeColor(java.awt.Color.red);
		java.awt.EventQueue.invokeAndWait(() -> rm.addRoi(r1));
		Thread.sleep(1500);
		java.awt.EventQueue.invokeAndWait(() -> rm.addRoi(new Roi(50, 50, 10, 10)));
		Thread.sleep(1500);
		java.awt.EventQueue.invokeAndWait(() -> rm.addRoi(new Roi(70, 70, 10, 10)));
		Thread.sleep(1500);
		check("roi exact: three steps", mu.undoCount(a.getID()) == u0 + 3 && rm.getCount() == 3);
		Roi orig = rm.getRoi(0);
		int pos0 = orig.getPosition(), c0 = orig.getCPosition(), z0 = orig.getZPosition();
		// The hyperstack is in front while undo/redo run on 'roiexact'.
		java.awt.EventQueue.invokeAndWait(() -> { b.getWindow().toFront(); WindowManager.setCurrentWindow(b.getWindow()); b.setPosition(2, 3, 1); });
		Thread.sleep(300);
		cmd(a, "Undo", "");
		Thread.sleep(300);
		cmd(a, "Undo", "");
		Thread.sleep(300);
		check("roi exact: two undos, one ROI left (" + rm.getCount() + ")", rm.getCount() == 1);
		Roi r = rm.getCount() > 0 ? rm.getRoi(0) : null;
		check("roi exact: name, color and position unchanged", r != null && "free one".equals(r.getName())
			&& java.awt.Color.red.equals(r.getStrokeColor()) && r.getPosition() == pos0 && r.getCPosition() == c0
			&& r.getZPosition() == z0);
		cmd(a, "Undo", "");
		Thread.sleep(300);
		check("roi exact: third undo (no 'changed since')", rm.getCount() == 0);
		cmd(a, "Redo", "");
		cmd(a, "Redo", "");
		cmd(a, "Redo", "");
		Thread.sleep(300);
		check("roi exact: three redos", rm.getCount() == 3 && rm.getRoi(0).getPosition() == pos0
			&& rm.getRoi(0).getCPosition() == c0);
		java.awt.EventQueue.invokeAndWait(() -> {
			rm.reset();
			rm.close();
		});
		Thread.sleep(1200);
		close(b);
		close(a);
	}

	/** A step on disk whose file is gone: dropped, the rest of the history goes on. */
	static void testDiskReadFailure() throws Exception {
		MultiUndo mu = MultiUndo.getInstance();
		long used0 = mu.usedBytes();
		ImagePlus a = show(IJ.createImage("diskfail", "8-bit random", 2000, 2000, 5));
		String[] hs = new String[5];
		try {
			MultiUndo.testLimit = 45L << 20;
			hs[0] = hash(a);
			for (int i = 1; i <= 4; i++) {
				cmd(a, "Add...", "value=1 stack");
				hs[i] = hash(a);
			}
		} finally {
			MultiUndo.testLimit = -1;
		}
		check("disk failure: steps on disk", mu.diskBytes() > 0);
		// Delete this session's files only (as a cleaner of the temp folder would).
		java.io.File session = DiskStore.currentSession();
		int deleted = 0;
		java.io.File[] fs = session == null ? null : session.listFiles((d, n) -> n.endsWith(".raw"));
		if (fs != null) for (java.io.File f : fs) if (f.delete()) deleted++;
		check("disk failure: files removed (" + deleted + ")", deleted > 0);
		cmd(a, "Undo", "");
		check("disk failure: newest step (in memory) still undone", hash(a).equals(hs[3]));
		for (int i = 0; i < 4; i++) cmd(a, "Undo", "");
		check("disk failure: history ends cleanly (" + mu.undoCount(a.getID()) + " left)", mu.undoCount(a.getID()) == 0);
		close(a);
		Thread.sleep(300);
		check("disk failure: no memory counted after close (" + MultiUndo.mb(mu.usedBytes() - used0) + ")", mu.usedBytes() <= used0 + (1L << 20));
	}

	/** No room for the copy of a stroke: ImageJ's own undo takes it, the older step is not skipped. */
	static void testStrokeWithoutRoom() throws Exception {
		MultiUndo mu = MultiUndo.getInstance();
		ImagePlus a = show(IJ.createImage("strokenoroom", "8-bit black", 160, 160, 1));
		try {
			java.awt.EventQueue.invokeAndWait(() -> {
				new ij.plugin.tool.BrushTool().run("pencil");
				ij.gui.Toolbar.setForegroundColor(java.awt.Color.white);
			});
			WindowManager.setCurrentWindow(a.getWindow());
			Thread.sleep(300);
			MultiUndo.testLimit = 1000; // no room for a plane copy
			stroke(a.getCanvas(), 20, 20, 80, 80);
			MultiUndo.testLimit = -1;
			check("no room stroke: painted", a.getProcessor().getStatistics().max > 0);
			check("no room stroke: no empty step (left to ImageJ's undo)", mu.undoCount(a.getID()) == 0);
		} finally {
			MultiUndo.testLimit = -1;
			IJ.setTool("rectangle");
		}
		close(a);
	}

	/** Manual table changes stay separate steps, even after a Measure run on the event thread (ROI Manager button). */
	static void testManualTableStepsSeparate() throws Exception {
		MultiUndo mu = MultiUndo.getInstance();
		ImagePlus a = show(IJ.createImage("manualtables", "8-bit ramp", 100, 100, 1));
		WindowManager.setCurrentWindow(a.getWindow());
		Thread.sleep(1200);
		int u0 = mu.undoCount(a.getID());
		int n0 = ij.measure.ResultsTable.getResultsTable().size();
		for (int k = 0; k < 3; k++) {
			java.awt.EventQueue.invokeAndWait(() -> IJ.run(a, "Measure", ""));
			Thread.sleep(2000);
		}
		check("manual tables: three measurements on the event thread, three steps (" + (mu.undoCount(a.getID()) - u0) + ")",
			mu.undoCount(a.getID()) == u0 + 3);
		cmd(a, "Undo", "");
		Thread.sleep(300);
		check("manual tables: one undo removes one row", ij.measure.ResultsTable.getResultsTable().size() == n0 + 2);
		// A macro writing the table without run(): one step.
		int u1 = mu.undoCount(a.getID());
		runInThread("Run$_macro-setresult", a, () -> IJ.runMacro(
			"for (i = 0; i < 20; i++) { setResult('x', nResults, i); updateResults(); wait(150); }"));
		Thread.sleep(1500);
		check("manual tables: setResult macro is one step (" + (mu.undoCount(a.getID()) - u1) + ")", mu.undoCount(a.getID()) == u1 + 1);
		cmd(a, "Undo", "");
		Thread.sleep(300);
		check("manual tables: its undo removes all 20 rows", ij.measure.ResultsTable.getResultsTable().size() == n0 + 2);
		close(a);
	}

	/** Creating and showing multichannel images off the event thread never fails because of our listener. */
	static void testCompositeCreateRace() throws Exception {
		final int[] errors = new int[1];
		final int[] done = new int[1];
		final String[] first = new String[1];
		final java.util.concurrent.atomic.AtomicBoolean stopFlag = new java.util.concurrent.atomic.AtomicBoolean();
		long t0 = System.currentTimeMillis();
		Thread worker = new Thread(() -> {
			for (int i = 0; i < 100 && !stopFlag.get(); i++, done[0]++) {
				try {
					ImagePlus base = IJ.createImage("race" + i, "16-bit ramp", 64, 64, 3, 1, 1);
					ij.CompositeImage ci = new ij.CompositeImage(base, IJ.COMPOSITE);
					ci.setTitle("race" + i);
					ci.show();
					ci.changes = false;
					ci.close();
				} catch (Throwable e) {
					errors[0]++;
					if (first[0] == null) first[0] = String.valueOf(e);
				}
			}
		}, "composite-race");
		worker.start();
		worker.join(120000);
		stopFlag.set(true); // never leave it running into later tests
		worker.join(30000);
		java.awt.EventQueue.invokeAndWait(() -> { });
		info("composite race: " + done[0] + " images in " + (System.currentTimeMillis() - t0) + " ms");
		check("composite race: images created and shown without error (" + done[0] + " done, " + errors[0] + " errors"
			+ (first[0] == null ? "" : ", " + first[0]) + ")", errors[0] == 0 && done[0] >= 20 && !worker.isAlive());
	}

	/** Our image listener must not change a macro's drawing state (line width, processor ROI). */
	static void testLineWidthKept() throws Exception {
		int bad = 0;
		for (int k = 0; k < 5; k++) {
			final String title = "linewidth" + k;
			runInThread("Run$_macro-lw", null, () -> IJ.runMacro(
				"newImage('" + title + "', '8-bit black', 300, 300, 1); setColor(255); setLineWidth(9);"
				+ " drawLine(20, 50, 280, 50); wait(300); drawLine(20, 150, 280, 150);"
				+ " for (i = 0; i < 20; i++) { drawLine(20, 200 + i, 280, 200 + i); } setLineWidth(1); wait(300);"));
			ImagePlus a = WindowManager.getImage(title);
			if (a == null || a.getProcessor().get(150, 146) != 255 || a.getProcessor().get(150, 222) != 255) bad++;
			if (a != null) close(a);
		}
		check("line width: a macro's setLineWidth survives our listener (" + bad + " of 5 thin)", bad == 0);
	}

	/** While another thread holds WindowManager's lock (Quit asking "Save changes?"), an image update must not block the event thread. */
	static void testNoEdtBlockOnWindowManager() throws Exception {
		ImagePlus a = show(IJ.createImage("wmlock", "8-bit ramp", 80, 80, 1));
		final boolean[] edtFree = new boolean[1];
		Thread holder = new Thread(() -> {
			synchronized (WindowManager.class) {
				a.setTitle("wmlock-saved"); // FileSaver does this: an UPDATED event for our listener on the event thread
				java.util.concurrent.CountDownLatch l = new java.util.concurrent.CountDownLatch(1);
				try {
					Thread.sleep(200);
					java.awt.EventQueue.invokeLater(l::countDown); // the next "Save changes?" dialog needs the event thread
					edtFree[0] = l.await(3, java.util.concurrent.TimeUnit.SECONDS);
				} catch (InterruptedException ignored) {
					Thread.currentThread().interrupt();
				}
			}
		}, "wm lock holder");
		holder.start();
		holder.join(10000);
		check("window manager lock: event thread not blocked by our listener", edtFree[0]);
		close(a);
	}

	/** A user-opened image (processor known, display base set): a macro's display change must not reset its line width. */
	static void testLineWidthAfterDisplayChange() throws Exception {
		MultiUndo mu = MultiUndo.getInstance();
		int bad = 0;
		for (int k = 0; k < 3; k++) {
			ImagePlus a = show(IJ.createImage("lwdisplay" + k, "8-bit black", 300, 300, 1));
			Procs.get(a);
			mu.rememberDisplayForTest(a);
			runInThread("Run$_macro-lwd", a, () -> IJ.runMacro(
				"setMinAndMax(10, 100); setColor(255); setLineWidth(9); wait(400); drawLine(20, 150, 280, 150); wait(100);"));
			if (a.getProcessor().get(150, 146) != 255) bad++;
			close(a);
		}
		check("line width after a display change: kept (" + bad + " of 3 thin)", bad == 0);
	}

	/** A macro command that replaces the processor (8-bit), with a busy event thread: the line width stays. */
	static void testLineWidthAfterTypeChange() throws Exception {
		MultiUndo mu = MultiUndo.getInstance();
		int bad = 0;
		for (int k = 0; k < 10; k++) {
			ImagePlus a = show(IJ.createImage("lwtype" + k, "16-bit black", 300, 300, 1));
			Procs.get(a);
			mu.rememberDisplayForTest(a);
			for (int j = 0; j < 20; j++) java.awt.EventQueue.invokeLater(() -> { try { Thread.sleep(5); } catch (InterruptedException ignored) { } });
			runInThread("Run$_macro-lwt", a, () -> IJ.runMacro(
				"run('8-bit'); setColor(255); setLineWidth(9); drawLine(20, 150, 280, 150); wait(50); drawLine(20, 220, 280, 220); wait(100);"));
			if (a.getProcessor().get(150, 146) != 255 || a.getProcessor().get(150, 216) != 255) bad++;
			close(a);
		}
		check("line width after 8-bit in a macro: kept (" + bad + " of 10 thin)", bad == 0);
	}

	/** A menu 8-bit while a macro waits, then B&C: the display change is its own step, undone before the type. */
	static void testDisplayAfterTypeChangeWhileMacroWaits() throws Exception {
		MultiUndo mu = MultiUndo.getInstance();
		ImagePlus a = show(IJ.createImage("typebc", "16-bit ramp", 300, 300, 1));
		Procs.get(a);
		mu.rememberDisplayForTest(a);
		Thread waiter = new Thread(() -> IJ.runMacro("wait(6000);"), "waiting macro");
		waiter.setDaemon(true);
		waiter.start();
		Thread.sleep(200);
		cmd(a, "8-bit", "");
		Thread.sleep(1500); // step end and grace period
		int n = mu.undoCount(a.getID());
		java.awt.EventQueue.invokeAndWait(() -> { a.setDisplayRange(20, 120); a.updateAndDraw(); });
		Thread.sleep(300);
		java.awt.EventQueue.invokeAndWait(() -> { a.setDisplayRange(40, 90); a.updateAndDraw(); });
		Thread.sleep(800);
		check("display after 8-bit while a macro waits: B&C is a step", mu.undoCount(a.getID()) == n + 1);
		cmd(a, "Undo", "");
		check("display after 8-bit while a macro waits: undo restores the range, keeps 8-bit",
			a.getBitDepth() == 8 && a.getDisplayRangeMax() != 90);
		waiter.join(10000);
		close(a);
	}

	/** Procs.keeping: puts back what getProcessor() reset, keeps a width a macro set meanwhile. */
	static void testKeepingLineWidth() throws Exception {
		ImagePlus a = show(IJ.createImage("keeping", "8-bit black", 100, 100, 1));
		ij.process.ImageProcessor k = Procs.get(a);
		int global = ij.gui.Line.getWidth();
		int other = global + 8;
		k.setLineWidth(global);
		Procs.keeping(a, () -> { a.getProcessor(); k.setLineWidth(other); });
		check("keeping: a width set meanwhile stays (" + k.getLineWidth() + ")", k.getLineWidth() == other);
		k.setLineWidth(other);
		Procs.keeping(a, () -> a.getProcessor());
		check("keeping: the width getProcessor() reset is put back (" + k.getLineWidth() + ")", k.getLineWidth() == other);
		close(a);
	}

	static boolean cmdWithin(ImagePlus imp, String command, String options, long ms) throws Exception {
		Thread t = new Thread(() -> {
			Macro.setOptions(options.isEmpty() ? null : options);
			new Executer(command).run();
			Macro.setOptions(null);
		}, command);
		WindowManager.setTempCurrentImage(t, imp);
		t.start();
		t.join(ms);
		if (t.isAlive()) return false;
		return MultiUndo.getInstance().awaitRestore(ms);
	}

	static java.awt.Button findButton(java.awt.Container c, String label) {
		for (java.awt.Component k : c.getComponents()) {
			if (k instanceof java.awt.Button && label.equals(((java.awt.Button) k).getLabel())) return (java.awt.Button) k;
			if (k instanceof java.awt.Container) {
				java.awt.Button b = findButton((java.awt.Container) k, label);
				if (b != null) return b;
			}
		}
		return null;
	}

	static void closeDialogs() {
		for (java.awt.Window w : java.awt.Window.getWindows())
			if (w instanceof java.awt.Dialog && w.isVisible() && !(w instanceof ij.plugin.frame.ContrastAdjuster)) {
				System.out.println("INFO closing dialog " + ((java.awt.Dialog) w).getTitle());
				w.dispose();
			}
	}

	static void drag(java.awt.Scrollbar sb, int to, int moves) throws Exception {
		int from = sb.getValue();
		for (int i = 1; i <= moves; i++) {
			int v = from + (to - from) * i / moves;
			java.awt.EventQueue.invokeAndWait(() -> {
				sb.setValue(v);
				java.awt.event.AdjustmentEvent ev = new java.awt.event.AdjustmentEvent(sb,
					java.awt.event.AdjustmentEvent.ADJUSTMENT_VALUE_CHANGED, java.awt.event.AdjustmentEvent.TRACK, v);
				for (java.awt.event.AdjustmentListener l : sb.getAdjustmentListeners()) l.adjustmentValueChanged(ev);
			});
			Thread.sleep(60);
		}
	}

	static void collectScrollbars(java.awt.Container c, List<java.awt.Scrollbar> out) {
		for (java.awt.Component k : c.getComponents()) {
			if (k instanceof java.awt.Scrollbar) out.add((java.awt.Scrollbar) k);
			else if (k instanceof java.awt.Container) collectScrollbars((java.awt.Container) k, out);
		}
	}

	static double[] range(ImagePlus imp) {
		return new double[] {imp.getDisplayRangeMin(), imp.getDisplayRangeMax()};
	}

	static boolean same(double[] a, double[] b) {
		return Math.abs(a[0] - b[0]) < 1e-6 && Math.abs(a[1] - b[1]) < 1e-6;
	}

	static String fmt(double[] r) {
		return String.format("[%.0f, %.0f]", r[0], r[1]);
	}

	// ---------------------------------------------------------------- helpers

	/** Runs a command exactly like a menu click and waits until the step is finished. */
	static void cmd(ImagePlus imp, String command, String options) throws Exception {
		runInThread(command, imp, () -> {
			Macro.setOptions(options.isEmpty() ? null : options);
			new Executer(command).run();
			Macro.setOptions(null);
		});
	}

	static void runInThread(String name, ImagePlus imp, Runnable r) throws Exception {
		Thread t = new Thread(r, name);
		if (imp != null) WindowManager.setTempCurrentImage(t, imp);
		t.start();
		t.join(60000);
		if (t.isAlive()) throw new IllegalStateException("'" + name + "' did not finish within 60 s");
		if (MultiUndo.getInstance() != null) MultiUndo.getInstance().awaitRestore(30000);
		Thread.sleep(300); // watcher + invokeLater
		ij.IJ.wait(0);
		java.awt.EventQueue.invokeAndWait(() -> { });
	}

	static ImagePlus show(ImagePlus imp) throws Exception {
		imp.show();
		java.awt.EventQueue.invokeAndWait(() -> { });
		Thread.sleep(200);
		return imp;
	}

	static void close(ImagePlus imp) throws Exception {
		imp.changes = false;
		imp.close();
		java.awt.EventQueue.invokeAndWait(() -> { });
	}

	static String hash(ImagePlus imp) throws Exception {
		MessageDigest md = MessageDigest.getInstance("SHA-1");
		ij.ImageStack s = imp.getStack();
		md.update((imp.getWidth() + "x" + imp.getHeight() + "x" + s.getSize() + "b" + imp.getBitDepth()).getBytes());
		for (int i = 1; i <= s.getSize(); i++) {
			Object p = s.getPixels(i);
			java.nio.ByteBuffer bb;
			if (p instanceof byte[]) md.update((byte[]) p);
			else if (p instanceof short[]) { short[] a = (short[]) p; bb = java.nio.ByteBuffer.allocate(a.length * 2); bb.asShortBuffer().put(a); md.update(bb.array()); }
			else if (p instanceof float[]) { float[] a = (float[]) p; bb = java.nio.ByteBuffer.allocate(a.length * 4); bb.asFloatBuffer().put(a); md.update(bb.array()); }
			else if (p instanceof int[]) { int[] a = (int[]) p; bb = java.nio.ByteBuffer.allocate(a.length * 4); bb.asIntBuffer().put(a); md.update(bb.array()); }
		}
		StringBuilder sb = new StringBuilder();
		for (byte x : md.digest()) sb.append(String.format("%02x", x));
		return sb.toString();
	}

	static void check(String name, boolean ok) {
		if (ok) passed++;
		else failures.add(name);
		System.out.println((ok ? "PASS " : "FAIL ") + name);
	}

	static void info(String msg) {
		System.out.println("INFO " + msg);
	}
}
