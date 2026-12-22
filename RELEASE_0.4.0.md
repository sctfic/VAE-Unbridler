# E-BikeCockpit 0.4.0 — Lopez Alban

- Mise à jour ESP32-S3 depuis les releases GitHub via le téléphone et Bluetooth.
- Nom ESP32 clignotant lorsqu’un nouveau firmware est disponible ; proposition
  d’installation au toucher et progression détaillée en six étapes.
- Dix secondes d’immobilité obligatoires ; annulation en cas d’impulsion de roue,
  de mouvement GPS ou de coupure Bluetooth avant activation.
- Deux partitions OTA alternées, contrôle SHA-256 sur téléphone et ESP32,
  confirmation du nouveau démarrage et repli en l’absence de confirmation.
- Première installation complète par USB nécessaire pour les anciennes cartes.

L’application conserve son identifiant Android et la configuration de signature
release existante. Voir `OTA.md` pour la préparation et la validation sur banc.
