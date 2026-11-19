# Locus for Android

Locus downloads travel from the board. On the map, each pale dot is a recorded fix. The blue dot is the board's last saved position, not the phone's location.

## Build and install

Use a phone running Android 17 (API 37) or later. From the repository root:

```sh
nix develop path:.#android
cd client/android
./gradlew assembleDebug
```

The APK is `app/build/outputs/apk/debug/app-debug.apk`. To install it, enable USB debugging on the phone, connect it to the computer, authorize debugging and run `./gradlew installDebug`.

Alternatively, open `client/android` in Android Studio Rabbit 2 or later. Use JDK 17, SDK Platform 37, Build Tools 37.0.0 and the included Gradle wrapper. The first build needs internet access.

## Optional: enable Google Maps

The bundled offline atlas needs no key. For Google road and terrain maps:

1. Link billing to your Google Cloud project, enable the [Maps SDK for Android](https://developers.google.com/maps/documentation/android-sdk/start) and create an API key.
2. Restrict the key to that SDK and to the Android app `dev.miao.locus` with the signing certificate's SHA-1. For debug builds, run `./gradlew signingReport` in `client/android`. For Play builds, use the Play app signing certificate.
3. Set `MAPS_API_KEY` in the build environment or in `client/android/local.properties`. Rebuild and reinstall. Do not commit the key. The APK contains it, so the restrictions matter.

## Connect and sync

Tap the connection button at the top right of the map. Choose one connection:

- **USB:** Connect the board to the phone with a data cable. Tap **Connect USB** if prompted and grant USB access.
- **Bluetooth:** Tap **Pair Locus** and select the board. For the first sync, connect the board to a trusted computer and open its first USB serial port (`if00`) with DTR enabled at 115200 baud. Tap **Pair for sync** on the phone and enter the six digits printed on that port, including leading zeros.

Tap **Sync** when offered, or **Check now** to look for more data. **Auto sync** downloads missing data without asking. Keep the app open and the board connected until the transfer finishes.

In **Segments on board**, tap a row to select it. Tap **UTC** to reverse the order. The selection menu has **Select all** and **Select all synced**. Sync or delete the selection. Delete keeps the newest file on the board and keeps all data saved on the phone.

## Map and travel data

- **Current location** centers on a fresh board fix. If none is available, it can use the phone's location for that tap without saving it to the trail.
- For a private map, choose **Map layers > Offline atlas**. Google maps send your IP address and the area you view to Google. The [offline map sources](app/src/main/assets/atlas/SOURCES.txt) include detailed roads only for the New York to Boston corridor.
- **Bluetooth privacy:** A Bluetooth client connected to the board can read its live position without pairing for sync.
- Use one board and card per app installation. Locus identifies recordings by their UTC start time, not by board. Recordings that start in the same second can have the same name.
- Hold a segment and choose **Export raw** to save a `.UBX` copy. An interrupted export can leave a partial copy.
- **Explored area > Delete a time interval** permanently removes travel from the phone. The UTC start is included; the end is not. Clearing app data or uninstalling removes all saved travel from the app. None of these actions erases the card.
