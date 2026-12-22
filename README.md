<p align="center"><img src="docs/icon.png" width="120" alt="The Chas!"></p>

<h1 align="center">The Chas!</h1>
<p align="center"><b>A phone cleaner that doesn't need cleaning.</b><br>
A free, open-source cleaner for Android with no Internet permission, ads or trackers.</p>

<p align="center"><img src="docs/preview.png" alt="Screens" width="900"></p>

## The name

*¡Chas!* is the sound of a finger snap in Spanish. One chas, and the junk is gone.

## Why this exists

Search any app store for "cleaner" and you'll find hundreds of apps that promise to free up
space and then fill your phone with ads, trackers, fake "boost" buttons, permissions they don't
need and sometimes outright harmful code. The thing you installed to clean your phone becomes
the junk.

**The Chas! exists to free people from that.** It does one job, deleting the files you no longer
want, and it does it in the open:

- **No Internet permission.** Android enforces it: the app physically cannot send anything off
  your phone. No ads, no analytics, no "cloud" anything.
- **No third-party libraries** beyond Kotlin's standard library: the rest of the app's code is in
  this repository. Nothing to smuggle in trackers through.
- **Nothing is deleted behind your back.** Every snap is reversible for at least 7 days, unless you
  sweep the dust yourself first, and the app tells you exactly what it will remove.
- **Tiny and fast.** Smaller than a single photo, and it scans tens of thousands of files in seconds with very
  little memory, because a cleaner shouldn't be heavy itself.
- **Free software (GPLv3).** Anyone can read, check, build and improve the code. Anyone who
  distributes a modified version has to publish their source too, so nobody can quietly turn it
  into the kind of app it was built to replace.

## What it does

- **Duplicates** found in three cheap steps: same size, then first and last 32 KB, then a full
  hash. One original per group is kept (camera copy first, then the one not from WhatsApp or
  Downloads, then the oldest). One hold snaps all the copies.
- **Probable memes**: a score for received WhatsApp images, plus all stickers and GIFs. It uses
  shape and size from the image header, bytes per pixel, whether the same image arrived more
  than once, and phone-screen shapes. Only unclear images get a quick look at a tiny preview,
  for flat areas, few colors and caption bands. Nothing leaves the phone.
- **WhatsApp by type**, screenshots, downloads, APKs, big files, Telegram and thumbnail caches,
  filtered by age.
- **System trash**: empties the `.trashed-…` files left by Files by Google and gallery apps in
  one go, without listing them.
- **Snap and reverse snap**: snapped files turn to *dust* (an instant move on the same storage).
  Any snap can be undone from the history. Dust older than 7 days is swept the next time you open
  the app, or whenever you choose. A duplicate whose kept copy was since deleted or changed is
  never swept automatically: it may be the last good one. The dust is a hidden folder,
  `.ChasDust`, so bring back what you want before uninstalling.
- **Hold to snap**: destructive actions fill up while you keep your finger (or Enter) down, so there are no
  accidental taps and no nagging dialogs.

## Privacy and safety

- The only permission is Android's *All files access*, needed to see WhatsApp media and other
  folders. There is no network permission at all; check `app/src/main/AndroidManifest.xml`.
- It never touches other apps' private data under `Android/` (except WhatsApp and Telegram media), nor
  WhatsApp databases or backups.
- Duplicate copies are only snapped if their original still exists on disk at that moment, and
  neither has changed since the scan.
- The last scan is kept in the app's private storage, so updates and restarts don't lose it. Uninstalling the app deletes it.
- Fingerprints of the files read are kept there too, to make the next scan faster.
- See [SECURITY.md](SECURITY.md) to report a problem.

## WhatsApp chats and groups

WhatsApp stores media by type, not by chat. The link between a file and its chat lives in
WhatsApp's encrypted database, which no other app can read without root. To clean by chat, use
WhatsApp › Settings › Storage and data › Manage storage, then come back for duplicates and memes.

## Install

Download `TheChas.apk` from [Releases](../../releases) on your phone and open it. Android will
ask you to allow installs from your browser. Only APKs published in this repository's Releases
are official.

## Build it yourself

Android 11+ (API 30). Open the project in Android Studio, or run
`gradle :app:assembleRelease` with Gradle 8.11.1+ and the Android SDK. Builds without the official
signing key are signed with your debug key: fine for testing, but they won't update an official
install.

## Releases

Run **Actions › Publish a version** with the new version and its notes. It sets `versionCode` and
`versionName` in `app/build.gradle.kts`, writes the changelog and tags it `v<versionName>`. GitHub
Actions then builds it, signs it with the official key and publishes `TheChas.apk` and
`TheChas.aab` to Releases, and to the Google Play testers once [that's set up](docs/google-play.md).
Doing those steps by hand and pushing the tag works too.
Store texts for F-Droid and other stores live in `fastlane/metadata/android/`.

## Contributing

Contributions are very welcome. Please read [CONTRIBUTING.md](CONTRIBUTING.md) first: the short
version is *keep it light, keep it offline, keep it honest*.

## License and trademark

Copyright (C) 2026 robansuini and The Chas! contributors.

The code is free software under the [GNU General Public License v3.0 or later](LICENSE).
You can use, study, modify and share it. If you distribute a modified version, you must publish
its full source under the same license.

The name **The Chas!** and its icon are not covered by the code license. Forks are welcome under
their own name and icon; see [TRADEMARK.md](TRADEMARK.md).

The gauntlet in the icon was traced from a free photo by McCutcheon on
[Pexels](https://www.pexels.com/photo/persons-hand-on-red-textile-3726946/).

