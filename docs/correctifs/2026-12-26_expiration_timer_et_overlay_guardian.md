# Correctif — Expiration du timer & persistance de l'overlay de session (Guardian — Custos Ultimus)

- **Date** : 2026-12-26
- **Périmètre** : `:guardian` (`GuardianEngine.kt`, `GuardianWatcherService.kt`)

## Symptômes
1. Un utilisateur pouvait rester plus longtemps sur une application (ex. YouTube) même après dépassement du timer / de la session.
2. Quitter une application (switch direct vers une autre app, retour à Custos Ultimus, écran éteint/verrouillé, ou événement `TYPE_WINDOW_STATE_CHANGED` manqué) ne faisait pas disparaître l'overlay flottant de session.

## Correctifs appliqués
Même correctif que sur `custos` (Custos Supremus) :
- **`GuardianWatcherService.kt`** : `readLiveForegroundPackage()` + `reconcileForegroundApp(nowMs)` toutes les secondes et dans `forceHomeIfBlocked()`, arrêt de session et masquage d'overlay sur écran éteint/verrouillé, compteur monotone `overlayGeneration` sur `applySessionOverlay()`.
- **`GuardianEngine.kt`** : `sessionLeftAtMs` (`SESSION_LEAVE_GRACE_MS = 3_000L`), `onScreenOffOrLocked()`, et ré-émission continue de `updateSessionOverlay(null)` + `forceHomeIfBlocked()` tant que `currentApp in activeBlockedApps`.
