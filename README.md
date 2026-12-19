# Multi Undo for Fiji / ImageJ

[![build](https://github.com/timbrederecke/multi-undo/actions/workflows/build.yml/badge.svg)](https://github.com/timbrederecke/multi-undo/actions/workflows/build.yml)

Fiji and ImageJ 1 can undo only **one** step. Multi Undo makes **Cmd+Z** (Windows/Linux: Ctrl+Z)
undo as many steps as memory allows, separately for every image window, with **Redo** on top.

It uses only public ImageJ 1 API (`Executer.addCommandListener`, `ImagePlus.addImageListener` and a
`Toolkit` AWTEventListener that only observes paint-tool mouse presses and window closing): no
bytecode patching, no reflection into ImageJ internals, no changes to other plugins. If in doubt it
falls back to ImageJ's own undo, so it should never leave you with less than ImageJ's built-in undo.

What can be undone:

- menu commands on the active image (filters, math, type changes, crop, scale, rotate, threshold,
  stacks and hyperstacks), also when run from macros and scripts; a whole macro is one step
- paint strokes (pencil, paintbrush, flood fill, spray can, eraser, overlay brush): one stroke, one step
- Brightness/Contrast changes, per channel on composite images
- commands that create or close images (Duplicate, Split Channels, ...)
- changes to the ROI Manager and the Results table
- closed images: **Edit > Multi Undo > Reopen Closed Image** brings back the last 5
- long histories: when the memory limit is reached, older steps move to a temporary folder on disk

See [Known limitations](#known-limitations) for what is not covered.

## Install

1. Quit Fiji.
2. Download `Multi_Undo-<version>.zip` from the
   [latest release](https://github.com/timbrederecke/multi-undo/releases/latest) (under "Assets") and unzip it.
3. Copy into your Fiji folder (the one that contains `plugins/` and `macros/`; in older macOS
   installations right-click Fiji.app > Show Package Contents):
   - `plugins/Multi_Undo-<version>.jar` to `plugins/`
   - `macros/AutoRun/Multi_Undo.ijm` to `macros/AutoRun/` (starts the plugin with Fiji)
4. Start Fiji. **Edit > Multi Undo > Multi Undo Status** writes "Multi-Undo <version> enabled" to the Log.

Keep only one `Multi_Undo-*.jar` in `plugins/`; delete the old one when updating.
Do not combine Multi Undo with another undo plugin.

**Plain ImageJ 1** (without Fiji): copy only the jar to `ImageJ/plugins/` and add
`run("Start Multi Undo");` to the `macro "AutoRun" { ... }` block in `ImageJ/macros/StartupMacros.txt`
(add the block if it is missing).

The user guide [docs/USER_GUIDE.md](docs/USER_GUIDE.md) (also in the zip) explains usage,
options and troubleshooting in detail.

## Menu (Edit > Multi Undo)

| Item | What it does |
|---|---|
| Start Multi Undo | starts the plugin (done by the AutoRun macro) |
| Redo | redoes the last undone step of the active image (assign a key under Plugins > Shortcuts > Add Shortcut...) |
| Reopen Closed Image | re-opens the most recently closed image, with its history |
| Multi Undo Options... | on/off, memory limit (% of the Java heap), largest image, disk space, closed images to keep, extra non-modifying commands, debug log |
| Multi Undo Status | history of the active image and the last message, in the Log |

## Compatibility

Tested with Fiji 2.18 (ImageJ 1.54p, Java 21) on macOS, and with Fiji on Ubuntu Linux. The jar is
Java 8 bytecode; older ImageJ versions and Windows have not been tested yet.

## How it works

- Before every command that changes the active image, a snapshot is stored:
  stack/pixels, dimensions, position, calibration, ROI, overlay, LUT(s), display range, title, info.
- `Edit > Undo` (Cmd+Z) is intercepted and restores the last snapshot of the active image.
  `Edit > Multi Undo > Redo` redoes it.
- A menu command plus its nested `IJ.run()` calls, or a whole macro, counts as one step.
- Steps that changed nothing (cancelled dialog) are dropped again.
- Images a command creates (Duplicate, Split Channels, ...) are closed again by Undo; Cmd+Z works
  in any of them. Recorded images a command closes (Split Channels closes the original) are
  re-opened by Undo, with their earlier undo history. Redo repeats both. Detection compares the
  open images at the start and the end of the command thread.
- Brightness/Contrast: display changes without a command (B&C window sliders, Auto, Reset; also
  per channel on composites) become undo steps of their own. Only the display state is stored
  (range, LUTs, mode), no pixels. Changes less than 1.5 s apart (one slider drag) form one step.
  RGB images are excluded: B&C changes their pixels, ImageJ's own undo handles that.
- Painting tools (pencil, paintbrush, flood fill, spray can, eraser, overlay brush; ImageJ's plugin tools and
  Fiji's macro tools): a Toolkit AWTEventListener sees the mouse press on an ImageCanvas before the tool
  does and copies the current plane; the stroke ends 300 ms after the release once the image stopped
  changing. Other interactive edits stay with ImageJ's own undo: if the pixels changed since our last
  step, the first Cmd+Z goes to ImageJ.
- ROI Manager list and Results table: copies (ROIs shared with the previous copy when unchanged)
  become part of the step that changed them; changes outside commands (manager buttons) are found by
  a 500 ms poll and become a step on the current image. Undo restores them only if nothing changed
  them since (they are global); the system Results table is refilled in place, never replaced.
- Disk: when the memory limit is reached the oldest snapshots are written raw to
  `java.io.tmpdir/MultiUndo-<user>/session-*` (default up to 20 GB, 2 GB disk always left free); dropped
  only when that is full. The folders are readable by their owner only; a folder that is a symbolic link
  or belongs to another user is never used or deleted. The folder is deleted on exit; folders of crashed sessions (lock file not held)
  at the next start.
- Reopen Closed Image: closing by the window button, File > Close or Close All (not from macros) keeps
  the image (its pixel arrays, no copy) with its undo history; the last 5 by default.
- Selection, overlay and LUT commands (Enlarge, Fit Spline, Add Selection, Remove Overlay, Fire,
  Invert LUT, ...) are light undo steps: only selection, overlay and display are kept, no pixels.
  They stay in order with the pixel steps (filter, Enlarge, Cmd+Z, Cmd+Z undoes both).
- Read-only commands (measure, analyze, export, plots, viewers; see `LIGHT_CLASSES`/`LIGHT_NAMES` in `MultiUndo.java`)
  take no copy. Should one of them change pixels after all, a checksum notices it and the next
  Cmd+Z goes to ImageJ's own undo first.
- Memory limit: % of the Java heap (default 25 %). Oldest steps are evicted first; an image
  larger than the limit is not snapshotted, its history is cleared, the status bar says so.
- Memory pressure: the newest pixel step of every image is held firmly (as ImageJ holds its one undo);
  older snapshots are held through soft references, so Java releases them before it would run out
  of memory. The released steps, and the steps only reachable through them, disappear from the
  history. Before a snapshot would leave less than 5 % of the heap (at least 128 MB) free, the
  plugin first drops its own oldest steps; only if that is not enough is the step left to
  ImageJ's own undo.
- While the newest step of an image is still running (a dialog open, a macro waiting, the Threshold
  window's thread), Cmd+Z on that image is ImageJ's own undo, as without this plugin.
- A command that closes images it did not copy (Images to Stack, Concatenate, ...) is not undoable
  (status bar says so). Undo never closes a result window it could not bring back by Redo
  (except virtual stacks, whose data stays on disk); it leaves it open with a status message.
- Scrolling through a stack is not an edit. Undo keeps the current title (Rename, Save As).
- At most 200 steps per image (selection, overlay and B&C steps hold no pixels, this bounds them).
- ImageJ2/SciJava menu commands are recorded like ImageJ 1 commands.

## Known limitations

- Starting any recorded command after an undo clears the redo history of that image, even if its
  dialog is then cancelled or the command changes nothing.
- Brightness/Contrast "Apply" to a whole stack cannot be undone at all (ImageJ itself offers no undo there).
- A macro that calls `setLineWidth()` at the very moment Multi Undo handles a display update of the
  same image may, rarely, draw with the previous or default line width.
- A ROI Manager / Results change made outside a command (by a script, say) becomes an undo step of
  the image that is active when it is noticed: up to about 0.5 s later (about 1.5 s after an undo/redo).
- Only the *active* image is snapshotted: Image Calculator with another image active, or
  commands that modify a non-active image, are not undoable from that image.
- A command that closes images it did not snapshot (Merge Channels with its source channels,
  Images to Stack, Concatenate) is not undoable at all.
- If a created image was changed afterwards, Undo of the creating step is refused until those
  later changes are undone (status bar says which image).
- Redo has no keyboard shortcut yet: Cmd+Shift+Z is the Channels Tool and Cmd+Y is Selection > Properties in Fiji
  (assign a key under Plugins > Shortcuts > Add Shortcut...).
- Virtual stacks are not undoable (they are never loaded into memory for a snapshot). A virtual
  stack *created* by a command is closed by Undo without being loaded, and cannot be redone.
- A macro step that needs more memory than the limit cannot be undone at all; the images it touched
  lose their history.
- Images an ImageJ macro opens itself (also before its first command) are the macro's: Undo does not
  re-open them if the macro closed them. This needs the IJ1 macro interpreter; for other script
  languages, an image a script creates before its first command is treated like the user's own (Undo re-opens it if the script closed it).
  A macro result that Undo could not bring back by Redo is left open (never closed without a way
  back). Windows created by a step longer than 5 s, and plot windows, are never closed by Undo.
- An image opened while two commands run (e.g. File > Open while a macro waits), or one that
  already has its own history, is never attributed to a running step.
- A step on a pooled thread (scripts, ImageJ2 commands) ends when the thread goes back to its pool;
  other long-lived threads (e.g. a REPL loop) end their step only when they die.
- Undo/redo run on a separate thread; the next command waits for them. It does not wait (to avoid a
  deadlock) if Fiji's event thread itself is waiting to start a command; it then may see the image
  before the restore.
- Undo/redo keep the way back only if it fits under the limit; otherwise they still restore, the
  status bar says what cannot be redone.
- With RGB images, planes above 64 MB, or after changing the slice, B&C "Apply" is not told apart
  from a display change, and an interactive edit within 1 s of a command may be taken as part of it.
- Under memory pressure Java may release several (or all but the newest) snapshots at once, after
  a full garbage collection pause; the history is then shorter. With `-XX:SoftRefLRUPolicyMSPerMB=0`
  history would be released at every garbage collection.
- Selections drawn or moved with the mouse are not undo steps (as in ImageJ itself).
- A command wrongly treated as read-only that changes pixels gets ImageJ's single undo only;
  it also does not clear the redo history.

## Feedback

Bug reports and ideas are welcome as [GitHub issues](https://github.com/timbrederecke/multi-undo/issues).
Please include the commands in their order, the image size and type, and the contents of the Log
window (turn on "Debug log" in Multi Undo Options for more detail).

## Build from source

Requirements: JDK 11 or newer (the build targets Java 8 bytecode) and Maven 3.

```bash
mvn package          # target/Multi_Undo-<version>.jar
scripts/package.sh   # also dist/Multi_Undo-<version>.zip (jar, AutoRun macro, user guide, README, LICENSE)
```

### Self test

The self test runs inside a real Fiji GUI: it opens and closes many windows, writes a result file and
quits Fiji by itself (about 6 minutes). Set `FIJI` to your Fiji folder (the one with `plugins/` and the
`fiji` launcher), then from the project folder:

```bash
cp target/Multi_Undo-*-tests.jar "$FIJI/plugins/Multi_Undo_SelfTest.jar"
"$FIJI/fiji" --no-splash --allow-multiple -- -macro "$PWD/src/test/resources/selftest.ijm" /tmp/multiundo-selftest.txt
rm "$FIJI/plugins/Multi_Undo_SelfTest.jar"
```

On Windows use `fiji.bat` from Git Bash. The line in the result file's self-test section reads
`SELFTEST n passed, 0 failed` when all is well. The last line removes the test jar again. Notes:

- Run it with the screen unlocked and the display awake: ImageJ waits for window activation, which
  never comes while the screen is locked; tests then time out or see stale images.
- On macOS the JDK's Metal renderer has rarely crashed (SIGSEGV in "Java2D Queue Flusher") at the
  Brightness/Contrast dialog step; that is a JDK issue: rerun, or add `-Dsun.java2d.metal=false`
  before `--` for the self test.
- To run single tests, use `src/test/resources/selftest-some.ijm` with the argument
  `<result file>|testA,testB`.
- [docs/RELEASE_CHECKLIST.md](docs/RELEASE_CHECKLIST.md) is the manual click-through checklist before a release.

## Releases

See [RELEASING.md](RELEASING.md): set the version in `pom.xml`, add a `CHANGELOG.md` entry, merge
through a pull request, then push a tag `v<version>`; GitHub Actions builds the zip and publishes the release.

## License

[MIT](LICENSE) © 2026 Tim and Jan Brederecke
