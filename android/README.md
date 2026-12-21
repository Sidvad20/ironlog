# Iron Log for Android

One Android app with everything in Iron Log plus a Bluetooth body-fat scale.

- **Iron Log itself**: the web app from the repository root (`index.html`, `ocr/`, icons) is bundled into
  the APK at build time and runs in a WebView, so every Iron Log feature is there and it works offline.
  The page talks to Android through `window.Android`: file saves and auto backup, Google Drive sign-in for
  Iron Log's Drive sync, and `openScale()`.
- **Scale**: the **Weigh on scale** button on the Weight tab opens a native screen that reads a Chipsea /
  OKOK scale (the ones the Leaone/OKOK app works with), works out body composition on the phone, saves to
  Health Connect, and hands the weigh-in back to Iron Log (`window.__scale`), which stores it as that day's
  `bw-` entry and syncs it like any other change.

On iPhone, keep using the web app at https://sidvad20.github.io/ironlog/; both sync through the same Drive
or GitHub sync.

## Getting the APK

Every push to `main` that touches the web app or `android/` builds the APK: open the **Actions** tab, pick
the latest **Iron Log Android APK** run, and download **IronLog-apk**. Publishing a GitHub release also
attaches `IronLog.apk` to it.

## Signing key

Google Drive sync inside the app only works with the key whose SHA-1 is registered as an Android OAuth
client in Iron Log's Google Cloud project (the project of the web client ID you use for Drive sync):

    package     com.ironlog.scale
    SHA-1       EF:76:C3:92:D4:87:80:83:DE:59:43:28:C5:52:94:B0:98:79:AC:4C

The key is never committed. CI reads it from two repository secrets:

- `KEYSTORE_BASE64`: the keystore file, base64-encoded (`base64 -w0 ironscale.jks`)
- `KEYSTORE_PASSWORD`: its password

For a local build, put the keystore at `android/keystore/ironscale.jks` and its password in
`android/keystore/password.txt` (both ignored by git). Without them the build uses the normal debug key and
everything works except Drive sync. Installing an APK signed with a different key over this one fails;
uninstall first (back up or sync your data before you do).

## Build locally

    cd android
    export ANDROID_HOME=/path/to/android-sdk   # needs platforms;android-37.2
    ./gradlew testDebugUnitTest assembleDebug

## Setup on the phone

1. Install the APK. Your Iron Log data is not on it yet: connect Cloud sync in Profile (GitHub or Google
   Drive) or restore a backup.
2. For Drive sync, first create the Android OAuth client above, then connect Google Drive in Profile with your
   usual client ID. Google's sign-in opens as a native sheet instead of a pop-up.
3. Weight tab → **Weigh on scale** → Settings: save height, birth year and sex (body fat needs them) and
   allow Health Connect. Close the Leaone/OKOK app, then step on the scale barefoot. The app pairs with the
   first scale that shows a weight.

## Code

- `MainActivity.kt`: the WebView, `window.Android`, and handing weigh-ins to Iron Log.
- `ScaleActivity.kt`, `ui/`: the weigh and scale settings screens.
- `ble/ScaleProtocol.kt`: decoding of the scale's Bluetooth messages (broadcast CA20/C0, OKOK CA10/CA11, OKOK Cloud FFF0).
- `ble/ScaleManager.kt`: scanning, pairing, GATT connection, one result per weigh-in.
- `body/BodyComposition.kt`: the Leaone app's body-fat formulas (from impedance, height, age, sex).
- `health/HealthWriter.kt`: Health Connect records.
- `drive/IronLog.kt`: the Iron Log entry for a weigh-in, and the native Drive token.
