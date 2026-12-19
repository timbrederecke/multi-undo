# Changelog

All notable changes are listed here. Versions follow [Semantic Versioning](https://semver.org/).
The release workflow copies the section of a version into its GitHub Release.

## [1.0.0] - 2026-12-19

First public release.

- Multi-level undo/redo per image window for ImageJ 1 menu commands, macros and scripts
  (Cmd+Z / Ctrl+Z; Redo under Edit > Multi Undo).
- Paint strokes (pencil, paintbrush, flood fill, spray can, eraser, overlay brush) are undo steps.
- Brightness/Contrast changes are undo steps, per channel on composite images.
- Commands that create or close images (Duplicate, Split Channels, ...) are undone and redone.
- ROI Manager and Results table changes are undoable.
- Reopen Closed Image: the last 5 closed images come back with their history.
- Older steps move to a temporary folder on disk when the memory limit is reached.
- Falls back to ImageJ's own undo wherever it cannot help; public ImageJ 1 API only.
