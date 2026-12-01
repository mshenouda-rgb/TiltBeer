# Tilt Beer 🍺

A fun "virtual beer" Android app. The whole screen is a pint: the beer stays level with real gravity
and sloshes a little, bubbles rise and the foam head wobbles. Tip the top of the phone toward your mouth
and the beer drains, with glug sounds. A full glass spills sooner than a nearly empty one, just like a real one.
Tap or shake to pour another. It keeps count of the beers you've finished.

- Plain Java, no libraries, no permissions, no audio files (sounds are generated in code)
- Android 8.0+ (minSdk 26, targetSdk 34)

## Get the APK (no Android Studio needed)

1. Create a new **empty** repository on GitHub (it can be private).
2. Upload the contents of this folder to it (on github.com use **Add file → Upload files** and drag in everything,
   including the hidden `.github` folder, or push it with git).
3. Open the repo's **Actions** tab. The **Build APK** workflow runs on its own (about 3 minutes).
4. Open the finished run and download **TiltBeer-apk** under *Artifacts*. Unzip it to get `app-release.apk`.
5. Copy it to your phone, open it and allow "Install unknown apps" for your file manager or browser when asked.

## Build locally instead

With Android Studio: **File → Open** this folder and press Run.
From the command line (Android SDK installed, Gradle 8.7+, JDK 17): `gradle assembleRelease`.

## Tuning

The constants at the top of `BeerView.java` control the feel: `DRINK_GAIN` and `DRINK_MAX` set how fast you
drink, `POUR_RATE` sets the refill speed, and the `threshold` line in `step()` sets how far you have to tip the phone.
