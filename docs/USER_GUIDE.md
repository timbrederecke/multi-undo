# Multi Undo for Fiji: User Guide

Version 1.0.1 · tested with Fiji 2.18 (ImageJ 1.54p, Java 21) on macOS, and with Fiji on Ubuntu Linux

Out of the box, Fiji can undo only **one** step. With this plugin, **Cmd+Z** (Windows/Linux:
Ctrl+Z) undoes any number of steps, separately for each image window.
**Edit > Multi Undo > Redo** restores them. A keyboard shortcut for Redo can be assigned under
**Plugins > Shortcuts > Add Shortcut…**.

## Installation

1. Quit Fiji.
2. Download the zip from the release page (`Multi_Undo-<version>.zip`, under "Assets") and
   unpack it.
3. Copy the following files into the Fiji folder (the folder that contains `plugins` and `macros`; in older macOS
   installations: right-click Fiji.app > Show Package Contents):
   - `plugins/Multi_Undo-<version>.jar` to `Fiji/plugins/`
   - `macros/AutoRun/Multi_Undo.ijm` to `Fiji/macros/AutoRun/`
4. Start Fiji. To verify, run **Edit > Multi Undo > Multi Undo Status**, which writes
   "Multi-Undo <version> enabled …" to the Log window.

### Plain ImageJ 1 (without Fiji)

The plugin also runs there. ImageJ 1 only lacks the `macros/AutoRun` folder, so step 3 changes
as follows:

- `plugins/Multi_Undo-<version>.jar` to `ImageJ/plugins/` (the `.ijm` file is not needed)
- In `ImageJ/macros/StartupMacros.txt`, add this line to the block `macro "AutoRun" { … }`. If the
  block does not exist yet, add the whole block at the end of the file:

  ```
  macro "AutoRun" {
    run("Start Multi Undo");
  }
  ```

Without this entry, the plugin becomes active only after **Edit > Multi Undo > Start Multi
Undo** has been clicked once (after every start). So far, the plugin has been tested only in
Fiji.

Keep only **one** `Multi_Undo-*.jar` in the `plugins` folder (delete the old one when updating).
The Fiji updater leaves both files alone.

## Disabling / uninstalling

- Temporarily: **Edit > Multi Undo > Multi Undo Options…**, then clear "Enabled". Cmd+Z is then
  exactly the normal ImageJ undo again. The setting is kept across restarts (if Fiji was quit
  normally).
- Completely: quit Fiji and delete the two files from step 3 (ImageJ 1: the jar and the line in
  `StartupMacros.txt`).

## What can be undone

- Every menu command that changes the image (filters, math, type conversion, cropping, resizing
  …).
- Commands that create new windows (Duplicate, Z Project, Split Channels …): Cmd+Z closes the
  new window or reopens the closed original.
- Selection, overlay and LUT commands (Enlarge, Add Selection, Invert LUT …).
- Brightness/Contrast changes (one slider drag = one step).
- A whole macro or script = **one** step. What is reverted is whatever was changed on images via
  menu commands (`run(...)`), starting from the first such command; macro functions such as
  `setPixel` or direct Java calls before it are not reverted.
- **Painting:** each stroke with Pencil, Paintbrush, Flood Fill, Spray Can, Eraser or Overlay
  Brush is one step (only the painted plane is stored). For other tools, the normal ImageJ undo
  (one step) still applies; the next Cmd+Z after that continues through the history.
- **ROI Manager and Results table:** changes (Add, Delete, Measure, Clear Results …) are steps of
  the image that was active at the time. Example: Measure, then Cmd+Z removes the row again.
  A macro that measures many times (`run("Measure")` …) is **one** step here as well. Clicks in the
  ROI Manager that follow each other closely (less than a second apart) can be merged into a
  single step.

## Reopening a closed image

**Edit > Multi Undo > Reopen Closed Image** reopens the most recently closed image as it was when
it was closed, with its entire undo history. It remembers the last 5 images (adjustable) that you
closed yourself (window button, File > Close, Close All), but not images closed by a macro. A
separate keyboard shortcut can be assigned under **Plugins > Shortcuts > Add Shortcut…**.
A closed image keeps occupying memory until it has been written to disk (a few seconds). If the
save dialog stays open for more than 2 minutes while closing, the image is not kept.

## Important limitations

- Very rarely: a macro that calls `setLineWidth()` at the exact moment Multi Undo is processing a
  display change of the same image draws with the previous or the default line width.
- Cmd+Z acts on the **active window**. Each window has its own history.
- Saved files are never restored.
- There is only one ROI Manager and one Results table for all images: if they have been changed
  in another image since the step, undo leaves them as they are (a note appears in the status
  bar). Results tables above 5 million cells are not copied.
- Memory: at most 25% of the Java memory is used for the history (adjustable). When that is full,
  the oldest steps are moved to disk (up to 20 GB, adjustable; in the system temp folder,
  subfolder `MultiUndo-<user name>`, readable only by you, deleted when Fiji quits). Only when that is full as well do the oldest
  steps disappear. Undoing a step from disk takes somewhat longer. The files there are
  unencrypted image data; after a crash they remain until Fiji is next started (then they are
  deleted). If you do not want that, set "Disk space for older steps" to 0 in
  Multi Undo Options.
- **Large images:** Images larger than 2048 MB (adjustable under Options; with little Java memory
  the smaller memory limit applies) get no history; the normal ImageJ undo applies there. Reason:
  the whole image is copied before every command; for large stacks this takes noticeable time
  ("saving undo state …" in the status bar).
- Virtual stacks (read from disk) are not copied; commands on them cannot be undone.
- An image that is opened (including by drag and drop) while a command is running is not
  attributed to that command; undo does not close it.
- Importers from other plugins (not from the ImageJ File menu) may be treated like a command that
  creates a new image: undo in the imported image then closes it (and redo brings it back).
  Workaround: add the menu name to the list of commands that change nothing under Options.
- Commands that close images without a copy (Images to Stack, Concatenate …) cannot be undone.
- Undo never closes a window that it could not restore via redo at the same moment (except for
  virtual stacks, whose data stays on disk). Like any redo, this option expires as soon as work
  continues on the source image or memory runs low. Undo never closes windows created by a command
  that ran longer than 5 s, nor Plot windows. A window that cannot be restored by undo stays open
  (a note appears in the status bar).
- **Do not install together** with another undo plugin: both take over Cmd+Z.
- While a command is still running on the image (dialog open, macro waiting, Threshold window),
  Cmd+Z there is the normal ImageJ undo.

## "Cmd+Z did nothing": what to do

1. Read the status bar at the bottom of the Fiji window. If the image has no step in the
   history, it says "Multi-Undo: no step for … - ImageJ's own undo", often with the reason (e.g.
   "larger than the per-image undo limit", "virtual stack").
2. **Edit > Multi Undo > Multi Undo Status**: shows in the Log window how many steps the active
   image has, and the last message.
3. If necessary, disable Multi Undo (see above): Fiji then behaves as it does without the plugin.
4. If Fiji reports "out of memory": lower the memory limit (%) in Options.

## Reporting bugs

Preferably as an issue on the project's GitHub page. Please include: the commands in their
order, the image size and type, and the contents of the **Log window** (Window > Log). Plugin
errors always appear there with "[Multi-Undo <version>]". For more detail, switch on "Debug log"
in Options beforehand.
