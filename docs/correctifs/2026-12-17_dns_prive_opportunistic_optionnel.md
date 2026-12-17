# Correctif : DNS privé optionnel (Opportunistic par défaut)

**Date :** 2026-12-17  
**Périmètre :** `:guardian` (`GuardianEngine.kt`) et `:app` (`DeviceOwnerHelper.kt`, `CommandReceiver.kt`)

## Symptôme
Lorsque Android est connecté à un Wi-Fi public qui bloque le port `853` (DNS-over-TLS), le paramètre système **DNS privé** forcé sur `b91912.dns.nextdns.io` par Guardian (`DISALLOW_CONFIG_PRIVATE_DNS`) empêche toute résolution DNS, même si **Tailscale** est configuré avec NextDNS en DoH (port `443`). De plus, le *Constitutional Guard* empêchait de repasser le DNS privé en mode **Opportunistic** tant qu'un délai de protection était actif.

## Cause racine
* `GuardianEngine.DEFAULT_PRIVATE_DNS` et `DeviceOwnerHelper.DEFAULT_PRIVATE_DNS` codaient en dur `"b91912.dns.nextdns.io"`.
* `GuardianEngine.setPrivateDnsHost()` bloquait la réinitialisation vers `null` (mode Opportunistic) dès qu'un délai de protection était actif.

## Correctif appliqué
1. Passage de `DEFAULT_PRIVATE_DNS` à `null` (dans `GuardianEngine.kt`) / `""` (dans `DeviceOwnerHelper.kt`) pour que le mode **Opportunistic** soit la valeur par défaut.
2. Ajout d'une migration unique (`private_dns_migrated_opportunistic`) au chargement de `guardian_state.json` pour basculer automatiquement l'ancien défaut `"b91912.dns.nextdns.io"` vers `null` (mode Opportunistic + levée de `DISALLOW_CONFIG_PRIVATE_DNS`) sans écraser un éventuel hôte personnalisé défini ultérieurement.
3. Autorisation du retour vers `null` (Opportunistic) dans `setPrivateDnsHost()` même lorsqu'un délai de protection est actif, afin de ne jamais bloquer la connectivité réseau / Tailscale.
