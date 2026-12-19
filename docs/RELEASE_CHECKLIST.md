# Multi Undo: Release checklist

A manual click-through checklist to run before a release.

Start Fiji fresh. After each item, check the status bar and the Log window briefly.
Tick what behaved as expected; where it deviates, note the Log contents.

- [ ] 1. **Startup:** Edit > Multi Undo > Multi Undo Status → Log shows "Multi-Undo <version> enabled"
      without having clicked "Start Multi Undo" beforehand.
- [ ] 2. **Basic function:** File > Open Samples > Blobs. Process > Filters > Gaussian Blur, then
      Edit > Invert. Cmd+Z twice (original), Edit > Multi Undo > Redo twice (inverted again).
      A third Cmd+Z with an empty history: nothing odd happens.
- [ ] 3. **Import:** Leave one image open, open File > Import > Image Sequence (or Bio-Formats).
      Apply a filter to the imported image, then Cmd+Z twice: the imported image stays open.
- [ ] 4. **Duplicate, original closed:** Image > Duplicate, close the original, apply a filter to the
      duplicate, Cmd+Z several times: the duplicate stays open, only the filter disappears.
- [ ] 5. **Duplicate with redo:** Duplicate, two filters on the duplicate, Cmd+Z three times (the third
      says in the status bar that the window has redo steps), Redo twice: both filters are back.
- [ ] 6. **Painting:** After a filter, make a brush stroke: the first Cmd+Z removes the stroke,
      the second the filter.
- [ ] 7. **Dialog with preview:** Open Gaussian Blur with "Preview", press Cmd+Z while the dialog is
      open (normal ImageJ behavior), then Cancel: no new step (Multi Undo Status).
- [ ] 8. **Threshold:** Image > Adjust > Threshold, Apply; a filter; Apply again; then Cmd+Z several
      times. Watch for skipped states.
- [ ] 9. **B&C:** Image > Adjust > Brightness/Contrast: drag the sliders, Auto, Reset – each is one
      Cmd+Z step. On an RGB image, Apply, then Cmd+Z.
- [ ] 10. **Hyperstack:** File > Open Samples > Mitosis. Split Channels, Cmd+Z (original is back).
      Z Project, Cmd+Z, Redo. Scroll through C/Z/T, then Cmd+Z: it works on the first press.
- [ ] 11. **Large image:** A stack over 2 GB (or set Options: "Largest image with undo" to a small
      value): filter; the status bar/Log names the reason, Cmd+Z performs the normal ImageJ undo.
      A stack just below the limit: the filter takes longer, status bar shows "saving undo state …",
      Cmd+Z works.
- [ ] 12. **Virtual stack:** File > Import > TIFF Virtual Stack: filter (notice, no hang),
      Z Project, Cmd+Z closes the projection.
- [ ] 13. **Macros:** A macro with several run() commands on an open image: one Cmd+Z reverts everything.
      A macro that opens its own image and leaves it as the result: Cmd+Z must not lose it.
      A macro with waitForUser: Cmd+Z during that time is the normal ImageJ undo.
- [ ] 14. **Disabling:** Options > Enabled off, open an image, Enabled on, run a macro on it, Cmd+Z:
      the image stays open. Disable while a macro is running, then check the status (0 MB).
- [ ] 15. **Paste:** Select a rectangle, Cmd+C, select another rectangle, Cmd+V. Press Cmd+Z once while
      the pasted content is still floating: it is gone. Paste again, fix it in place by clicking
      outside, Cmd+Z: gone as well, the step before it is preserved.
- [ ] 16. **Installation from the zip:** Install into a fresh Fiji copy (only the files from the zip),
      start Fiji, repeat item 1.
- [ ] 17. **Recorder and memory:** With Plugins > Macros > Record open: Cmd+Z appears as run("Undo");.
      Run a Groovy or Jython script on an image, then Cmd+Z. Close all images,
      Plugins > Utilities > Monitor Memory: usage drops. Quit and restart Fiji:
      settings are still there.
- [ ] 18. **Painting (Fiji tools):** Pencil, Paintbrush and Flood Fill tools from the Fiji toolbar,
      two strokes each on an image, also on a stack (slice 3). Each Cmd+Z reverts exactly one stroke,
      other slices remain unchanged; Redo repaints it.
- [ ] 19. **ROI Manager:** Add two selections with "t", delete one in the ROI Manager with Delete.
      Cmd+Z in the image: the deleted one is back; Cmd+Z again: the second one disappears.
- [ ] 20. **Results:** Measure (m) three times, Cmd+Z: one row fewer; then Measure again: no
      "Save measurements?" prompt, the table continues normally.
- [ ] 21. **Closed image:** Edit an image, close it with the red button ("Don't Save"),
      Edit > Multi Undo > Reopen Closed Image: the image is back, Cmd+Z reverts the edit.
      With "Cancel" in the save dialog: the image stays open, Reopen has nothing new.
- [ ] 22. **Disk:** Filter a large stack (~1 GB) several times, Multi Undo Status: "… on disk" > 0 MB.
      Undo all steps with Cmd+Z. Quit Fiji: the `MultiUndo-<user name>` folder in the temp folder is
      empty (Mac: Terminal `open $TMPDIR/MultiUndo-$USER`).
