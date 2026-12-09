# ChessOverlay10m

Application Android native en **Kotlin** dédiée à l'entraînement sur parties d'échecs rapides de **10 minutes**, combinant :
- Capture d'écran temps réel (`MediaProjection` dans `OverlayForegroundService`),
- **Détection automatique du camp (Blancs ou Noirs)** dès la stabilisation de l'échiquier en analysant les rangées du bas (`rangées 1-2` visuelles) face aux rangées du haut (`rangées 7-8` visuelles) : les pièces situées en bas déterminent automatiquement le camp de l'utilisateur (`flipped` + trait `w` / `b`), sans réglage manuel obligatoire, y compris lors du lancement d'une nouvelle partie,
- **Mémoire persistante des 64 cases (`a1`–`h8`)** dans `BoardTracker` : conserve l'état complet des 64 cases et leurs patchs de référence d'un coup à l'autre, ne met à jour que les cases modifiées détectées par `MAE` (en filtrant les surbrillances et la flèche d'overlay `OverlayChromaFilter`), et reconstruit le `FEN` complet sans jamais perdre les pièces non déplacées,
- **Réévaluation automatique à chaque coup (Blancs et Noirs)** : dès qu'un coup blanc ou noir est stabilisé, met à jour le trait (`w` ou `b`), envoie `position fen ...` et `go movetime 200` à Stockfish, et actualise immédiatement l'évaluation et le meilleur coup,
- **Anti-répétition des coups conseillés (`MoveHistoryAdvisor` + `MultiPV`)** : conserve l'historique des derniers coups joués et des derniers `FEN` évalués pour éviter les allers-retours immédiats et les boucles de position en sélectionnant automatiquement l'alternative suivante dans `MultiPV` (`PV2 anti-rép.`) ou en signalant la répétition (`⚠ Répétition`),
- **Lecture temps réel de la barre d'évaluation (`eval_bar_bbox`)** : zone dédiée calibrable (`EvalBarReader` + cadre visuel `EvalBarGuideView`) qui mesure la proportion Blancs/Noirs de la barre à chaque coup et bascule automatiquement en repli sur l'évaluation Stockfish si la barre est absente ou masquée,
- Classification des cases via l'interface `PieceClassifier` (`HeuristicPieceClassifier` intégré immédiatement fonctionnel, ou modèle `.tflite` optionnel dans `assets/`),
- Moteur **Stockfish 16 NNUE UCI ARM64** local limité à un Elo d'entraînement configurable (`UCI_Elo 1600`, `movetime 200 ms`, `MultiPV 2`),
- Overlay flottant déplaçable (`FloatingOverlayView`) avec bouton `ON/OFF`, badge camp/trait/source (`Barre XX%` ou `SF`), lecture compacte (`+X.XX` ou `MX`), flèche non bloquante (`FLAG_NOT_TOUCHABLE`) et alerte de gaffe (`blunderDropCp = 150 cp`).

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
│       │   │       └── libstockfish.so        # Binaire natif Stockfish 16 NNUE ARM64
│       │   ├── java/com/chessoverlay10m/
│       │   │   ├── engine/
│       │   │   │   ├── EngineAnalysis.kt
│       │   │   │   ├── MoveHistoryAdvisor.kt
│       │   │   │   └── UciEngineClient.kt
│       │   │   ├── vision/
│       │   │   │   ├── ChessPosition.kt
│       │   │   │   ├── PieceClassifier.kt
│       │   │   │   ├── EvalBarReader.kt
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

## Configuration & calibrage (`eval_bar_bbox` et détection du camp)

Dans l'écran principal (`MainActivity` / `OverlaySettings`) :
1. **Détection automatique du camp (`auto_detect_side = true` par défaut)** : compare automatiquement la couleur dominante des pièces sur les deux rangées inférieures face aux deux rangées supérieures dès que le plateau est stable, ajuste `flipped` (`false` = Blancs en bas, `true` = Noirs en bas) et suit chaque demi-coup (`w` / `b`).
2. **Zone de barre d'évaluation (`eval_bar_bbox`, par défaut `"0,22,3,45"` en `%` d'écran : gauche, haut, largeur, hauteur)** : un cadre fin non bloquant indique la zone lue à l'écran (contour **vert** lorsque la barre bimodale Blanc/Noir est reconnue, **orange** lors du repli automatique sur Stockfish).

## Où placer `libstockfish.so` (ARM64)

Placez votre exécutable Android ARM64 (`aarch64` / `arm64-v8a`) renommé en `libstockfish.so` exactement à l'emplacement suivant :

```text
app/src/main/jniLibs/arm64-v8a/libstockfish.so
```

> **Note :** Un binaire officiel Stockfish 16 NNUE ARM64 (`arm64-v8a`) est déjà inclus à cet emplacement dans ce dépôt pour permettre une utilisation immédiate de l'APK compilé. Grâce à `useLegacyPackaging = true` (`app/build.gradle.kts`), Android extrait automatiquement `libstockfish.so` dans `nativeLibraryDir` avec la permission d'exécution (`+x`), avec repli d'extraction automatique dans `UciEngineClient.resolveStockfishExecutable`.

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
