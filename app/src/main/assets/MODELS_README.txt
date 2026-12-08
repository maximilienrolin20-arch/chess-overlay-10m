Emplacement du modèle TFLite optionnel de classification des pièces (13 classes) :

Placez votre fichier modèle sous le chemin exact suivant avant de compiler :
  app/src/main/assets/piece_classifier.tflite

Spécification d'entrée / sortie attendue par TflitePieceClassifier :
  - Entrée : [1, H, W, 3] (ex. 64x64 RGB, float32 normalisé [0.0..1.0] ou uint8 [0..255])
  - Sortie : [1, 13] scores ou probabilités dans l'ordre des classes :
      0: empty
      1: wP, 2: wN, 3: wB, 4: wR, 5: wQ, 6: wK
      7: bP, 8: bN, 9: bB, 10: bR, 11: bQ, 12: bK

Si app/src/main/assets/piece_classifier.tflite est absent, l'application bascule
automatiquement sur HeuristicPieceClassifier (opérationnel sans modèle externe).
