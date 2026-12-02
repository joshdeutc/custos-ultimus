# Correctif — Quarantaine des APK hors Play Store & Pré-approbation Whitelist (02/12/2026)

## 1. Symptôme observé
* Sur le Google Pixel 8a (`41111JEKB22083`), l'installation d'une application via APK local hors Google Play Store (ex. **Custos Studio**, `com.custos.studio.app`) échouait systématiquement sans aucune notification de quarantaine :
  * L'APK était désinstallé silencieusement en moins d'une seconde (`Rejected PC/ADB install: com.custos.studio.app -> Uninstalled`).
  * Même en passant par une pré-demande manuelle du nom de package (`✏️ Saisir un nom de package...` -> `com.custos.studio.app`), la demande disparaissait et l'application ne pouvait pas être installée.

---

## 2. Cause racine (3 bugs combinés)
1. **Auto-désinstallation immédiate des APK hors Play Store** :
   * Dans `GuardianEngine.kt` (`onPackageAdded`, `enforceLockdown`, `requestAppAddition`) et `WhitelistManager.kt` (`onPackageAdded`, `enforce`, `requestAppAddition`), tout package dont l'installeur n'était pas `com.android.vending` (Play Store) était immédiatement masqué, suspendu et **désinstallé silencieusement** (`uninstallPackageSilently` / `uninstallAppSilently`), sans poster `notifyAppQuarantined()` et en refusant `requestAppAddition()` si l'APK était installé.
2. **Destruction des demandes en quarantaine (`pendingRequests`) dans `onPackageRemoved()`** :
   * Lorsqu'un APK pré-demandé était installé puis désinstallé (automatiquement par Guardian ou manuellement par l'utilisateur pendant les 5h d'attente), l'événement `ACTION_PACKAGE_REMOVED` déclenchait `onPackageRemoved()`, qui purgeait non seulement `allowedPackages` mais aussi **`pendingRequests`** — effaçant purement et simplement la demande en attente (`App uninstalled: com.custos.studio.app -> Purged from whitelist`).
3. **Purge immédiate en « ghost app » dès la fin du délai de pré-approbation** :
   * Lorsqu'une pré-demande manuelle (`com.custos.studio.app`, pas encore installée) arrivait au terme de son délai de quarantaine (5h) et passait dans `allowedPackages`, la première exécution de `enforceLockdown()` / `enforce()` détectait `pkg !in installedSet` et la supprimait immédiatement de `allowedPackages` comme application « fantôme » (`ghostAllowed`) avant que l'utilisateur ait le temps de lancer l'APK.

---

## 3. Correctif appliqué (Custos Supremus, Custos Studio & Custos Ultimus)
Appliqué de manière cohérente sur les 3 dépôts (`custos`, `custos-studio`, `custos-ultimus`) dans `GuardianEngine.kt` et `WhitelistManager.kt` :
1. **Quarantaine unifiée pour tous les APK (Play Store et hors Play Store)** :
   * Suppression de l'auto-désinstallation sur-le-champ et du rejet dans `requestAppAddition()` pour les packages hors `com.android.vending`.
   * Tout APK non autorisé installé (Play Store, fichier `.apk` local ou ADB) est immédiatement **masqué + suspendu en quarantaine**, reste inutilisable pendant tout le délai (ex. 5h), et déclenche la notification interactive **`notifyAppQuarantined()`** (*« Toucher pour demander l'ajout à la Whitelist »*).
2. **Préservation des `pendingRequests` lors d'une désinstallation** :
   * `onPackageRemoved()` purge toujours `allowedPackages` (garantissant qu'une app déjà autorisée puis désinstallée repasse par la quarantaine), mais ne supprime plus une demande en cours dans `pendingRequests` (qui reste annulable manuellement via le bouton *Annuler*).
3. **Fenêtre de grâce de 24h pour les pré-approbations (`pre_approved_until`)** :
   * Ajout du champ persisté `pre_approved_until` (`PRE_APPROVED_GRACE_MS = 24h`) dans `GuardianState` et `WhitelistState` (synchronisé via `getWhitelistStateJson()`).
   * Lorsqu'une pré-demande expire alors que le package n'est pas encore installé, il bénéficie de **24 heures** pendant lesquelles la purge `ghostAllowed` l'ignore. Dès l'installation effective (`onPackageAdded` / présence dans `installedSet`), la grâce est immédiatement consommée et le comportement anti-réinstallation normal s'applique.
