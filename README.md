# ChessOverlay10m

Application Android native en **Kotlin** dédiée à l'entraînement sur parties d'échecs rapides de **10 minutes**, combinant :
- Capture d'écran temps réel (`MediaProjection` dans `OverlayForegroundService`),
- Suivi différentiel `8x8` par `MAE` et maintien de l'état `FEN` + trait (`BoardTracker` + `ChessPosition`),
- Classification des cases via l'interface `PieceClassifier` (`HeuristicPieceClassifier` intégré immédiatement fonctionnel, ou modèle `.tflite` optionnel dans `assets/`),
- Moteur **Stockfish UCI ARM64** local limité à un Elo d'entraînement configurable (`UCI_Elo 1600`, `movetime 200 ms`),
- Overlay flottant déplaçable (`FloatingOverlayView`) avec bouton `ON/OFF`, lecture compacte (`+X.XX` ou `MX`), flèche non bloquante (`FLAG_NOT_TOUCHABLE`) et alerte de gaffe (`blunderDropCp = 150 cp`).

## Architecture du projet

```text
ChessOverlay10m/
├── build.gradle.kts
├── settings.gradle.kts
├── gradle.properties
├── app/
│   ├── build.gradle.kts
│   └── src/
│       ├── main/
│       │   ├── AndroidManifest.xml
│       │   ├── assets/
│       │   │   └── MODELS_README.txt          # Emplacement optionnel pour piece_classifier.tflite
│       │   ├── jniLibs/
│       │   │   └── arm64-v8a/
│       │   │       └── libstockfish.so        # Binaire natif Stockfish ARM64
│       │   ├── java/com/chessoverlay10m/
│       │   │   ├── engine/
│       │   │   │   ├── EngineAnalysis.kt
│       │   │   │   └── UciEngineClient.kt
│       │   │   ├── vision/
│       │   │   │   ├── ChessPosition.kt
│       │   │   │   ├── PieceClassifier.kt
│       │   │   │   └── BoardTracker.kt
│       │   │   ├── overlay/
│       │   │   │   └── FloatingOverlayView.kt
│       │   │   ├── service/
│       │   │   │   └── OverlayForegroundService.kt
│       │   │   └── ui/
│       │   │       ├── OverlaySettings.kt
│       │   │       └── MainActivity.kt
│       │   └── res/
│       └── test/java/com/chessoverlay10m/
│           └── ChessOverlayUnitTest.kt
```

## Où placer `libstockfish.so` (ARM64)

Placez votre exécutable Android ARM64 (`aarch64` / `arm64-v8a`) renommé en `libstockfish.so` exactement à l'emplacement suivant :

```text
app/src/main/jniLibs/arm64-v8a/libstockfish.so
```

> **Note :** Un binaire officiel Stockfish ARM64 (`arm64-v8a`) est déjà inclus à cet emplacement dans ce dépôt pour permettre une utilisation immédiate de l'APK compilé. Grâce à `useLegacyPackaging = true` (`app/build.gradle.kts`) et `android:extractNativeLibs="true"` (`AndroidManifest.xml`), Android extrait automatiquement `libstockfish.so` dans `nativeLibraryDir` avec la permission d'exécution (`+x`) sur Android 8 à Android 15, avec repli d'extraction automatique dans `UciEngineClient.resolveStockfishExecutable`.

## Modèle `.tflite` optionnel (13 classes)

Par défaut, l'application utilise `HeuristicPieceClassifier` (aucun fichier externe requis). Pour activer l'inférence neuronale 13 classes (`empty`, `wP`..`wK`, `bP`..`bK`), déposez votre modèle sous :

```text
app/src/main/assets/piece_classifier.tflite
```

`PieceClassifierFactory` le détecte et bascule automatiquement sur `TflitePieceClassifier`.

## Compilation de l'APK (`./gradlew assembleDebug`)

Depuis la racine du projet `ChessOverlay10m` :

```bash
chmod +x ./gradlew
./gradlew assembleDebug
```

L'APK installable est généré à l'emplacement :

```text
app/build/outputs/apk/debug/app-debug.apk
```

Pour exécuter également les tests unitaires JVM :

```bash
./gradlew testDebugUnitTest
```
