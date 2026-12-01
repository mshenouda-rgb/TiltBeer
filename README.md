# Tilt Beer 🍺

A fun "virtual beer" Android app. The whole screen is a pint: the beer stays level with real gravity
and sloshes a little, bubbles rise and the foam head wobbles. Tip the top of the phone toward your mouth
and the beer drains, with glug sounds. A full glass spills sooner than a nearly empty one, just like a real one.
Tap or shake to pour another. It keeps count of the beers you've finished.

- Plain Java, no libraries, no permissions, no audio files (sounds are generated in code)
- Android 8.0+ (minSdk 26, targetSdk 34)

## Get the APK

On your Android phone, open https://github.com/mshenouda-rgb/TiltBeer/releases/download/latest/TiltBeer.apk
(or the **Releases** section of this repo) and tap **TiltBeer.apk**. Open the download and allow
"Install unknown apps" when asked. Every push to `main` rebuilds the APK and replaces that release.

## Build locally instead

With Android Studio: **File → Open** this folder and press Run.
From the command line (Android SDK installed, Gradle 8.7+, JDK 17): `gradle assembleRelease`.

## Tuning

The constants at the top of `BeerView.java` control the feel: `DRINK_GAIN` and `DRINK_MAX` set how fast you
drink, `POUR_RATE` sets the refill speed, and the `threshold` line in `step()` sets how far you have to tip the phone.
