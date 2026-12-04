# Custos Ultimus — Directives d'Action pour les Agents IA

Ce dépôt (**`custos-ultimus`**) est la variante dédiée administrée par Joshua (pour un appareil tiers / testée sur Samsung Galaxy A53 5G `RZCT30L9EGJ`), totalement isolée de **Custos Supremus** (`custos`) et de **Custos Studio** (`custos-studio`).

---

## 1. Identité & Isolation
* **Dépôt GitHub** : `github.com/joshdeutc/custos-ultimus`
* **Guardian (`:guardian`)** : `com.jo.custos.ultimus.guardian` (Device Owner — provisionnement : `adb shell dpm set-device-owner com.jo.custos.ultimus.guardian/com.jo.custos.guardian.GuardianAdminReceiver`)
* **Console UI (`:app`)** : `com.jo.custos.ultimus.app`
* **Clé de signature dédiée** : `misha-release.jks` (alias `misha-release`, Cold Storage sur clé USB externe uniquement, jamais stockée sur le PC ; configurée dans les secrets de l'environnement GitHub `CustosUltimus` de `joshdeutc/custos-ultimus`).
* **NE JAMAIS cibler le Pixel 8a (`100.104.70.72:5555`)** : ce dépôt cible uniquement les appareils de test (`RZCT30L9EGJ`) ou l'appareil cible dédié.

---

## 2. Sécurité & Invariants
1. **AUCUNE PORTE DÉROBÉE LOGICIELLE** : Pas de `REMOVE_OWNER`, pas de `clearDeviceOwnerApp`, pas de suppression de règles par ADB.
2. **VERROUILLAGE FACTORY RESET (`DISALLOW_FACTORY_RESET`)** : `UserManager.DISALLOW_FACTORY_RESET` et `UserManager.DISALLOW_SAFE_BOOT` sont activés en permanence par le Device Owner (`GuardianEngine.kt`). La seule porte de sortie est la publication d'une release GitHub signée (`misha-release.jks`) via le workflow Time-Locked.
3. **IMMUNITÉ SYSTÈME ABSOLUE (Anti-Bootloop)** : Ne **JAMAIS** masquer (`setApplicationHidden`) ou suspendre (`setPackagesSuspended`) une application système (`FLAG_SYSTEM` / `FLAG_UPDATED_SYSTEM_APP`) ni `com.google.android.permissioncontroller`.
4. **CARAPACE & COUVRE-FEUX RÉSEAU** : Embarque toute la base `v1.27` (Carapace 3 s / 0 s au reboot, Couvre-feu Partage de connexion `@system:tethering`, Couvre-feu Internet total `@system:internet` via Always-On Blackhole VPN sans suspension d'app).
5. **MODÈLE A — DURCISSEMENT SEUL, ZÉRO DÉLAI (Retrait & Ajout Whitelist via GitHub Release uniquement)** : `PERMANENT_APP_LIMITS`, `PERMANENT_CURFEW` et `PERMANENT_SCREEN_RULES` sont à `true` dans `:guardian` et `:app`. Sur l'appareil et via ADB, **seul le durcissement est autorisé** (aucun délai général, aucun planning de délai, aucun délai de quarantaine Whitelist, aucun déverrouillage des paramètres, aucune annulation du Mode Nucléaire, et aucune autorisation de nouvelle app dans la Whitelist : toute app installée hors Whitelist est bloquée/masquée indéfiniment, sans auto-autorisation même avec un ancien délai à 0). Le seul moyen d'assouplir/retirer des règles, d'autoriser une nouvelle app ou d'annuler un Mode Nucléaire est de publier une nouvelle release GitHub signée (`misha-release.jks`) via `ConfigManager.kt` (`:guardian` et `:app`) : `GITHUB_RELEASE_ALLOWED_WHITELIST_PACKAGES`, `GITHUB_RELEASE_REVOKED_*`, `GITHUB_RELEASE_DISABLE_WHITELIST`, `GITHUB_RELEASE_CANCEL_NUCLEAR`, ou incrémenter `GITHUB_RELEASE_RULES_RESET_VERSION`.
6. **POLITIQUE ZÉRO-TRACE (Releases, Artefacts CI & PC local)** : Voir [docs/POLITIQUE_ZERO_TRACE_APK_ET_RELEASES.md](docs/POLITIQUE_ZERO_TRACE_APK_ET_RELEASES.md). Interdiction d'`actions/upload-artifact` sur les APK signés, purge automatique des anciennes releases/tags/artefacts CI, et suppression immédiate sur le PC de tout APK release téléchargé ou compilé après installation.
