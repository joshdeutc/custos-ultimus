# Correctif : Blocage des Custom Tabs / WebViews Bbox (`Bbox - Page de connexion`)

**Date :** 2026-12-18  
**Périmètre :** `RouterAdminGuard.kt` (`:app` et `:guardian`)

## Symptôme
L'ouverture de `https://mabbox.bytel.fr/` dans une Custom Tab / WebView sans barre d'URL visible (titre `Bbox - Page de connexion`) n'était pas interceptée par `RouterAdminGuard`.

## Cause racine
* `ROUTER_DOMAIN_MARKERS` ne contenait pas `"bbox - page de connexion"`.
* `isBrowserUrlBarNode()` ne scannait que les IDs de barre d'adresse (`url`, `omnibox`, `address`, `location`, `search_box`), ignorant les titres de toolbar / Custom Tab (`title`, `toolbar`).

## Correctif appliqué
* Ajout de `"bbox - page de connexion"` dans `ROUTER_DOMAIN_MARKERS`.
* Ajout de `id.contains("title")` et `id.contains("toolbar")` dans `isBrowserUrlBarNode()`.
