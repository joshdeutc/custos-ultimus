# Correctif 2026-12-14 — Écrasement silencieux de `limits.json` lors de l'édition d'un couvre-feu avec modification granulaire en attente

- **Date** : 14 décembre 2026
- **Sévérité** : Critique (perte de configuration différée après expiration du timer de protection)
- **Périmètre corrigé** : `custos` (`:app` & `:guardian`), `custos-ultimus` (`:app` & `:guardian`), `custos-studio` (`:app`)

---

## 1. Symptôme observé

Après la modification d'une règle de couvre-feu (*Curfew*) le **13/12/2026 à 22:56:37** sur le Pixel 8a, l'ensemble des limites d'applications (`limits`) et des autres règles de couvre-feu (`period_blocks`) a disparu le **14/12/2026 à 04:56:37** (exactement **21 600 secondes = 6 heures** plus tard), ne laissant dans `limits.json` que l'unique couvre-feu modifié (`00:00-18:00`, `protection_delay_sec: 21600`).

---

## 2. Cause racine (Chaîne de défaillance)

Le bug provenait de la collision entre le nouveau système de modifications différées **granulaires** (`targetType = "APP_LIMIT" | "CURFEW" | "INSTALL_BLOCK"`) et l'ancien chemin d'édition globale (`loadEditableConfig()` + `saveConfigWithDelay()`) encore utilisé par l'éditeur de couvre-feux :

1. **`DelayManager.getLatestPendingConfigJson()` ne filtrait pas `targetType == "FULL_CONFIG"`** :
   - Lorsqu'une modification granulaire était déjà en attente dans `delay_config.json` (par exemple un assouplissement sur une limite d'application ou un couvre-feu), son champ `newLimitsJson` contenait le JSON **d'un seul élément** (`{"package": ...}` ou `{"packages": ..., "blocked_hours": ...}`), et non un document complet `Config` (`{"limits": [...], "period_blocks": [...]}`).
2. **`ConfigManager.fromJsonString()` acceptait silencieusement un JSON non-`Config` en renvoyant une configuration vide** :
   - `parseConfig(JSONObject(pendingJson))` réussissait sans lever d'exception, ne trouvait ni `"limits"`, ni `"period_blocks"`, ni `"install_blocks"`, et retournait `Config(emptyList(), emptyList(), emptyList())` au lieu de `null`.
3. **`MainActivity.showCurfewHoursDialog` / `buildPeriodRuleRow` construisaient alors une config tronquée** :
   - `val cur = loadEditableConfig()` recevait `Config([], [], [])`.
   - `saveConfigWithDelay(Config([], [newRule], []))` comparait `old = loadEditableConfig()` (également vide !) avec `newConfig` (0 limite, 1 couvre-feu), concluait à un **durcissement pur (`mustDefer = false`)** côté UI et appelait immédiatement `ConfigManager.saveConfig(this, newConfig)`.
4. **Bombe à retardement de 6h dans `:guardian`** :
   - En recevant ce `candidateJson` quasi vide via `GuardianClient.requestConfigChange(jsonStr)`, `GuardianService` l'a comparé à sa vraie configuration complète active. Détectant la disparition de toutes les règles protégées par `protection_delay_sec = 21600` (6h), Guardian a refusé l'écrasement immédiat mais a **programmé un `PendingConfigUpdate(targetType = "FULL_CONFIG")` à `22:56:37 + 6h = 04:56:37`**.
   - À `04:56:37`, `DelayManager.applyPendingConfigsIfReady()` a exécuté ce `FULL_CONFIG`, écrasant la configuration active de Guardian.

---

## 3. Correctifs appliqués (Défense en profondeur)

1. **Validation stricte du schéma dans `ConfigManager.fromJsonString()`** :
   - Rejet immédiat (`return null`) des chaînes vides et de tout objet JSON non vide qui ne possède aucune des clés racines `"limits"`, `"period_blocks"` ou `"install_blocks"`. Un payload unitaire (`AppLimit`, `PeriodBlockRule`, `InstallBlockGroup`) ne peut plus jamais être interprété comme une configuration complète vide.
   - Ajout du test unitaire de non-régression `testFromJsonStringRejectsGranularSingleRulePayloads` dans `ConfigManagerTest.kt`.
2. **Filtrage strict et reconstruction granulaire dans `DelayManager`** :
   - `getLatestPendingConfigJson()` filtre désormais exclusivement `targetType == "FULL_CONFIG" && newLimitsJson.isNotBlank() && executeAt > now`.
   - Ajout de `DelayManager.getEffectiveEditableConfig(context)` qui part toujours de `ConfigManager.loadConfig(context)` et applique proprement chaque mise à jour en attente selon son `targetType` (`APP_LIMIT`, `CURFEW`, `INSTALL_BLOCK`, `FULL_CONFIG`), utilisé par `MainActivity.loadEditableConfig()`.
   - Correction de `cancelAppLimitUpdate()` et ajout de `cancelCurfewUpdate()` sans appel destructif global à `GuardianClient.cancelPendingConfigChange()` afin de ne pas purger les autres modifications indépendantes en attente.
3. **Migration de l'édition et de la suppression des couvre-feux vers les mises à jour granulaires (`targetType = "CURFEW"`)** :
   - `showCurfewHoursDialog` et le bouton `Delete` de `buildPeriodRuleRow` opèrent désormais directement sur `ConfigManager.loadConfig(this)`.
   - Tout durcissement ou ajout de couvre-feu s'applique immédiatement en préservant intactes `cur.limits` et `cur.installBlocks`.
   - Tout assouplissement ou suppression de couvre-feu passe par `DelayManager.requestCurfewUpdate()` / `DelayManager.requestCurfewDelete()` (déjà supportés et validés par `GuardianService` / `saveValidatedDelayStateJson` dans Guardian `v1.31`), éliminant tout snapshot `FULL_CONFIG` susceptible d'écraser des règles adjacentes à l'expiration du délai.
   - Mise à jour de `refreshDelayUI()`, `refreshPeriodBlocksUI()` et `buildPeriodRuleRow()` pour afficher fidèlement les cartes granulaires `CURFEW` et `INSTALL_BLOCK`.
