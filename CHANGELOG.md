# Changelog

All notable changes are listed here. Versions follow [Semantic Versioning](https://semver.org/).
The release workflow copies the section of a version into its GitHub Release.

## [1.0.1] - 2026-12-19

### Security

- The folder for undo data moved to disk is now per user (`MultiUndo-<user name>` in the temp
  folder), readable by its owner only, and used only if it is a real folder owned by that user.
  Cleaning up after a crash never follows symbolic links. On Linux machines shared by several
  users, another account could previously read that data or, with a planted link, make the
  start-up cleanup delete files of the user starting Fiji. With default settings, macOS and Windows
  were not affected (their temp folders are per user).
- Folders left by version 1.0.0 are removed at start if they belong to the user.

### Documentation

- Ubuntu Linux added to the tested platforms.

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
