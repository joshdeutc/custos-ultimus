# Correctif 2026-12-14 — Filtrage ciblé des pages d'administration box/routeur dans `CaptivePortalLogin` et navigateurs

- **Date** : 14 décembre 2026
- **Périmètre** : `custos` (`:app` & `:guardian`) et `custos-ultimus` (`:app` & `:guardian`)

---

## 1. Problème

Lorsque la box coupe Internet selon ses plages horaires, Android détecte une absence d'accès Internet et affiche le bouton/notification **« Se connecter au réseau »**, ouvrant la WebView système `CaptivePortalLogin` (`com.google.android.captiveportallogin` / `com.android.captiveportallogin`) sur l'interface locale d'administration de la box — contournant à la fois les navigateurs bloqués et le DNS privé (NextDNS).

Désactiver `captive_portal_mode` ou supprimer `CaptivePortalLogin` aurait bloqué l'accès aux Wi-Fi publics (hôtels, gares, cafés).

---

## 2. Solution implémentée (`RouterAdminGuard`)

Ajout de `RouterAdminGuard` dans `:app` (`AppWatcherService`) et `:guardian` (`GuardianWatcherService`) :
- **Périmètre ciblé** : inspecte uniquement `CaptivePortalLogin` (texte visible dans les 150 premiers nœuds) et les barres d'adresse/URL des navigateurs (`viewIdResourceName` contenant `url`, `omnibox`, `address`, `location`, `search_box`).
- **Marqueurs d'administration box/routeur** :
  - IPs de passerelle box avec bornes strictes : `192.168.1.254`, `192.168.1.1`, `192.168.0.1`
  - Domaines/titres ISP : `mafreebox.freebox.fr`, `freebox os`, `livebox.home`, `gestionbbox.lan`, `mabbox.bytel.fr`, `box.sfr.fr`, `monmodem`, `routerlogin.net`, `tplinkwifi.net`, `asusrouter.com`
- **Préservation des Wi-Fi publics** : tout portail captif public (`wifi.sncf`, `portal.wifirst.net`, portails d'hôtels/cafés) reste 100 % accessible.
- **Action** : en cas de correspondance, exécute `GLOBAL_ACTION_BACK` puis `GLOBAL_ACTION_HOME` avec un cooldown de `500 ms` (et scan throttlé à `150 ms` sur `TYPE_WINDOW_CONTENT_CHANGED`).
