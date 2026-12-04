# Correctif — Faux positifs WhatsApp (`text:Statut`) et filtrage Stories publiques Snapchat (`opera_viewer`) — v1.31

**Date** : 04/12/2026  
**Version cible** : `v1.31` (Guardian Release via GitHub Time-Lock 2 h + Custos Supremus UI Debug local)  
**Appareil concerné** : Google Pixel 8a (`41111JEKB22083`)

---

## 1. Symptômes observés

### A. WhatsApp — Éjections en boucle dans *Confidentialité* et sur le lecteur vidéo
* En ouvrant **WhatsApp → Paramètres → Confidentialité**, ou en **tapant sur l'écran lors de la lecture d'une vidéo** dans WhatsApp, Guardian éjectait immédiatement l'application vers l'écran d'accueil (`HOME`).
* Trace exacte relevée dans `logcat` (`Custos.Guardian.Watcher`) :
  ```text
  12-04 15:31:07.373 W/Custos.Guardian.Watcher( 4118): Guardian protection activated: screen_escape_fallback -> forcing HOME
  12-04 15:31:07.374 W/Custos.Guardian.Watcher( 4118): WhatsApp — part 1: text:Statut -> escape (home)
  12-04 15:31:08.331 I/SelfControl.Event( 4118): [SCREEN_RULE] WhatsApp — part 1 text:Statut -> home, reached=false
  ```
* Bilan de santé de la règle `WhatsApp — part 1` dans `screen_rules.json` : **59 succès / 256 échecs**.

### B. Snapchat — Stories non-amis / publiques accessibles depuis les stories d'amis & 346 échecs sur `Snapchat — part 2`
* Après la fin d'une story d'ami, Snapchat enchaîne automatiquement dans `opera_viewer` sur des stories publiques / créateurs / Discover / sponsorisées.
* La règle `Snapchat — part 2` (`opera_viewer`, `base_image_layer_container`, `spotlight_container`, `favorite`) affichait **13 succès / 346 échecs**.

---

## 2. Causes racines

### A. WhatsApp (`WhatsApp — part 1`)
1. **Marqueur textuel ambigu à un seul mot (`text:Statut`)** :
   * `"statut"`, `"statuts"` et `"status"` manquaient dans `ScreenRuleManager.GENERIC_TEXT_PHRASES`.
   * Dans **Paramètres → Confidentialité**, la ligne de réglage de visibilité des statuts s'intitule exactement `Statut`.
   * Dans le **lecteur vidéo WhatsApp**, taper sur l'écran fait apparaître la barre de contrôles contenant l'action rapide de partage en statut (`text` / `contentDescription` = `Statut`).
2. **Absence de filtrage sur `blocked_ids` au chargement (`parseRule`)** :
   * `ScreenRuleManager.parseRule()` nettoyait `allowed_ids` mais laissait intacts les marqueurs génériques déjà enregistrés dans `blocked_ids`.
3. **Repli brutal `goHome`** :
   * Sur ces sous-écrans sans barre de navigation inférieure (`com.whatsapp:id/navigation_bar_item_icon_container`), `tapNavItem()` échouait et `performScreenEscape()` déclenchait systématiquement `goHome("screen_escape_fallback")`.

### B. Snapchat (`opera_viewer` partagé + échappement par coordonnées aveugles)
1. **Conteneur partagé** : `com.snapchat.android:id/opera_viewer` et `com.snapchat.android:id/base_image_layer_container` sont utilisés **à la fois** pour les Snaps/Stories d'amis (légitimes) et pour Spotlight / Discover / Stories publiques (à bloquer).
2. **Échappement inefficace en plein écran** : en plein écran dans `opera_viewer`, la barre inférieure (`ngs_chat_icon_container`) est masquée. `performScreenEscape()` basculait alors sur `tapSnapchatChat()` (tap aveugle à `(31.6%, 90.9%)`), qui ne quitte pas le lecteur plein écran (346 échecs).

---

## 3. Correctifs appliqués

### A. Assainissement des marqueurs génériques (`ScreenRuleManager.kt` — `:guardian` et `:app`)
* Ajout de `"statut"`, `"statuts"`, `"status"` dans `GENERIC_TEXT_PHRASES`.
* Ajout de `com.snapchat.android:id/opera_viewer` et `com.snapchat.android:id/base_image_layer_container` dans `PACKAGE_GENERIC_IDS` afin d'éviter leur capture lors de futurs apprentissages.
* Ajout de `isAmbiguousBlockedMarker(id)` appliqué dans `parseRule()` (`blocked.filterNot { isAmbiguousBlockedMarker(it) }.ifEmpty { blocked }`) :
  * Sur la règle existante `WhatsApp — part 1`, `text:Statut` est neutralisé automatiquement au chargement, tout en conservant les 3 marqueurs sans ambiguïté de l'onglet Actus (`text:Ajouter un statut`, `text:Trouver des chaînes`, `desc:Rechercher des chaînes`).
  * Aucun impact sur les autres règles existantes (`Play Store — part 1/2`, `Snapchat — part 1/2/3`).

### B. Moteur dédié Snapchat (`GuardianWatcherService.kt` — `:guardian`)
* Ajout de `enforceSnapchatRestrictions(rules)` dans `GuardianWatcherService` (modèle identique à `enforceInstagramRestrictions`), actif dès qu'une règle Snapchat Discover / Spotlight / Opera est configurée :
  * **Hors `opera_viewer`** : exécution normale des règles d'onglets (Discover `df_large_story`, Spotlight `spotlight_container`, Caméra `camera_page`) via tap sur l'onglet Chat (`ngs_chat_icon_container`), en ignorant les conteneurs Opera partagés.
  * **Dans `opera_viewer`** :
    * Les Snaps et **Stories d'amis** restent 100 % autorisés.
    * `findSnapchatPublicStoryMarker()` inspecte les nœuds visibles (budget borné, recyclage systématique, throttle 120 ms) pour détecter les marqueurs propres aux **stories non-amis / publiques / créateurs / Discover / éditeurs / Spotlight / publicités** (`spotlight_container`, `favorite`, `subscribe*`, `publisher*`, `public_story`, `public_profile`, `ad_slug`, `sponsored`, `up_next`, `boost_`, ainsi que les libellés FR/EN exacts ou préfixés comme `S'abonner`, `Abonné`, `Subscribe`, `Subscribed`, `Suivre`, `Follow`, `+ Ajouter`, `Ajouter en ami`, `Sponsorisé`, `Sponsored`, `Publicité`, `Discover`, `Découvrir`, `Spotlight`, `Story publique`, `Profil public`, `À suivre`, `Up Next`, `Pour vous`, `Commentaires`).
    * En cas de détection, `escapeSnapchatOpera()` tente d'abord le tap sur `ngs_chat_icon_container` (si la barre inférieure est visible, ex. onglet Spotlight), puis exécute **`GLOBAL_ACTION_BACK`** en plein écran (avec escalade vers `goHome` après 2 échecs consécutifs en moins de 2,5 s).
