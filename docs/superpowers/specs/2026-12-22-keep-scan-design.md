# Keep the scan between sessions: design

First of three separate deliveries. The next two are richer previews (videos and documents, on
long-press) and lists in blocks by size and date; each gets its own design.

## Why

The scan result only lives in memory (`Store`). Updating the app, Android closing it in the
background or a reboot all lose it, and the user has to scan again.

## Goals

- When an analysis ends, save the file list, the duplicates and the memes in the app's private
  storage. Nothing leaves the phone; uninstalling deletes it.
- On opening, show that result at once, with how long ago it was made.
- In the background, take files that no longer exist off the lists. New files show up with
  "Scan again".
- Scanning again only analyzes the content of files that are new or changed.
- A file that changed since the scan is never snapped nor deleted; the app says so.
- A saved scan that is damaged or in an older format is dropped, and the app asks for a scan as
  it does today.

## Non-goals

- Scanning by itself, or on a schedule.
- Keeping an analysis that was interrupted or cancelled halfway: the last whole one stays saved.
- Keeping the scan on the update that brings this: the current version saved nothing.

## Constraints

- No Internet permission and no new libraries. Android 11+ (API 30). Stay light: up to about
  100,000 files.
- All app texts are in English.
- The saved format has its own version number. It must **not** depend on the app version, or
  every update would lose the scan again.

## Approaches

1. **Own binary file (chosen).** The index is already made of flat arrays, so writing them out is
   small and fast, and loading needs no conversion.
2. SQLite (built into Android). Queries we don't need, and slower to write 100,000 rows.
3. Save nothing and scan by itself on opening. Little code, but it repeats all the reading and
   uses battery every time.

## Design

- **Saved scan:** `scan.bin` in the app's `noBackupFilesDir` (backups and transfers to
  another phone never copy it), with a format number and a checksum. It is
  written to a temporary file and then renamed, so a full disk or a sudden close leaves the
  previous one intact. It is saved when an analysis ends and after each snap, reverse snap or
  system trash emptying.
- **Fingerprints:** `prints.bin`, with what was read from each file (partial and full hash; image
  shape and look), filed by path, size, date and the system's own change time (ctime). Apps can
  set a file's date but not its ctime, so a file rewritten with its old date is read again. If the
  ctime can't be read, the file is always read; so are files on SD cards and USB drives, whose usual
  formats (FAT, exFAT) take the ctime from the date an app can set. Only loaded while analyzing.
- **On opening:** load, show, and check in the background which files exist. A file that exists
  again (undone snap, SD card back in) returns to the lists.
- **Before snapping or emptying:** size and date must match the scan. If not, the file stays and
  the result says how many stayed. For duplicates the ctime must match too, both of the copy and of
  the one that stays; undoing a snap refreshes it.
- **Duplicates list:** when a file disappears from a group, the rest of the group is unselected. The
  app never turns its own preselection into every copy.

## Left to the builder (calls made here, not discussed)

- A changed file stays on the list until the next scan; only missing ones leave it.
- If saving fails, nothing is shown: the app works as it does today.
- When something stayed or couldn't be moved, the result shows in the app's own notice bar: Android
  12+ cuts toasts to two lines.
- A scan from this session still says "scanned in 3.8 s"; a loaded one says "scanned 2 days ago".
