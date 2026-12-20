# Contributing to The Chas!

Thanks for helping. The Chas! exists to be the opposite of the junk "cleaner" apps, so a few
rules are non-negotiable:

1. **No network.** The app must never request the `INTERNET` permission or any other network
   access.
2. **No ads, analytics, trackers or telemetry** of any kind, including "anonymous" ones.
3. **No new third-party libraries** unless there's no reasonable alternative. Every dependency
   is code we have to trust on people's phones. Discuss it in an issue first.
4. **Nothing irreversible without the user's explicit action.** Deleting goes through the dust
   (snap / reverse snap) unless the user chooses to sweep.
5. **Stay light.** Measure memory and APK size before and after your change, ideally with a large
   WhatsApp folder (10,000+ files).

## How to contribute

- Bugs and ideas: open an issue with your Android version, phone model and what you expected.
- Code: fork, make your change on a branch, and open a pull request. Every pull request is built
  automatically.

## License of contributions

By submitting a contribution you agree that it is licensed under the GPLv3 or later, the same
license as the project.
