# Sending releases to the Google Play testers

Each release can go to one Google Play testing track by itself. It's off until the steps below are
done once, and all of them work from a phone's browser. It never publishes to production: that
stays a manual step in Play Console.

The app must already be in Play Console with a first version uploaded by hand, using the same
upload key.

1. **Google Cloud.** Create a project at [console.cloud.google.com](https://console.cloud.google.com),
   open Cloud Shell (the `>_` button) and run, with your project's id:

   ```
   curl -fsSLO https://raw.githubusercontent.com/robansuini/thechas/main/tools/release/google-play-setup.sh
   bash google-play-setup.sh YOUR-PROJECT-ID
   ```

   It prints two values for step 3. It creates no keys or passwords.

2. **Play Console › Users and permissions › Invite new user.** Use the `PLAY_SERVICE_ACCOUNT`
   address. Under *App permissions* add only The Chas!, with only **Release apps to testing
   tracks** (plus *View app information (read-only)* if the Console asks for it). Give it no account
   permissions and no production permission.

3. **GitHub › Settings › Secrets and variables › Actions.**
   - Secrets: `PLAY_SERVICE_ACCOUNT` and `PLAY_WIF_PROVIDER`, from step 1.
   - Variable: `PLAY_TRACK`, the name of the testing track. The first closed track is usually
     `alpha`; others use the name you gave them. If it's wrong, nothing is sent and the log lists
     the tracks that exist.

Then run **Actions › Send to Google Play testers** to send the latest release and check it works.

To turn it off, delete the `PLAY_TRACK` variable.

## Foreground service (`dataSync`) declaration

The app uses `FOREGROUND_SERVICE_DATA_SYNC` (`ScanService`) so user-started local storage scans
continue reliably when the user leaves the app or locks the screen. Play Console asks for this
declaration once under **Policy and programs › App content › Foreground service permissions**
(if the section doesn't appear yet, download `TheChas.aab` from the latest GitHub Release and save
it as a draft on a testing track first).

Suggested answers for the **Data sync** checkbox:

- **Other / Local data processing description:**
  > When the user taps "Scan my phone" or "Scan again" (or "Analyze" on Similar photos), The Chas!
  > runs a local, offline scan across device storage to index files, compute SHA-256 hashes for
  > exact duplicates, calculate perceptual hashes (dHash) for visually similar photos, and score
  > probable memes. The foreground service keeps this user-initiated scan running if the user
  > switches apps or locks the screen, displays a live progress notification with a Cancel button,
  > and posts a completion notification when finished. The app has no Internet permission; nothing
  > leaves the device.
- **User impact if deferred:**
  > The user explicitly taps Scan and watches live progress in the app and notification shade.
  > Deferring the scan prevents them from reviewing duplicates, similar photos, and memes to free
  > storage space when they requested it.
- **User impact if interrupted:**
  > On phones with tens of thousands of files, interrupting the scan mid-way loses the in-progress
  > index, duplicate comparison, and analysis results, forcing the user to restart the scan from
  > scratch.
- **Demonstration video (short unlisted link, e.g. YouTube or Drive):**
  1. Tap **Scan my phone** / **Scan again** (showing the explicit user action).
  2. Pull down the notification shade to show the ongoing **Scanning your phone…** notification
     with live progress and the **Cancel** button.
  3. Switch to the home screen or another app while the scan keeps advancing (and optionally show
     the **Scan complete** notification when done).

Once saved in Play Console, run **Actions › Send to Google Play testers** to publish the existing
release bundle to the testing track without rebuilding.
