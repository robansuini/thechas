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
