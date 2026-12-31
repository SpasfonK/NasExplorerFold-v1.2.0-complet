# NasExplorer Fold v1.2.1 (Honor Magic V2 / Android Pliable & Mobile)

Déclinaison mobile et pliable de **NasExplorerTV**, optimisée pour le **Honor Magic V2** (MagicOS / écrans interne et externe).

## Nouveautés v1.2.1 — Moteur SMB2/3 Turbo & Anti-Coupure Vidéo
- **Double moteur SMB intelligent** : utilise **SMBJ (SMB2/3 multi-crédits 1 Mo)** pour multiplier le débit en copie et lecture vidéo (3× à 8× plus rapide), avec **repli transparent sur `jcifs-ng` optimisé (64 Ko + buffer 256 Ko)** pour les anciens NAS SMBv1 (LaCie, WD My Book).
- **Fin des coupures vidéo à 30 secondes** : suppression du timeout socket sur flux actif, `soTimeout`/`sessionTimeout` SMB portés à 10 minutes, correction du bug de double-flux et **tampon de prélecture asynchrone (~4 Mo en RAM)** dans le proxy HTTP.
- **Anti-bridage MagicOS** : acquisition d'un `WifiLock` (`LOW_LATENCY` / `HIGH_PERF`) et d'un `WakeLock` dans `LocalSmbProxyService` pendant les lectures et envois.
- **Débit temps réel** : affichage direct de la vitesse (`Mo/s`) et du protocole utilisé (`[SMB2/3]` ou `[SMBv1]`) pendant les transferts.
