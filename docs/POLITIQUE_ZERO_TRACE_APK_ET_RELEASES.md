# Politique Zéro-Trace : Releases GitHub, Artefacts CI et APK Locaux

> **Directive obligatoire pour tout agent IA** travaillant sur **Custos Supremus** (`custos`), **Custos Ultimus** (`custos-ultimus`) ou **Custos Studio** (`custos-studio`).

---

## 1. Pourquoi cette politique existe

Un ancien APK signé avec la clé officielle (contenant par exemple moins de protections, une ancienne règle révoquée, ou une faille corrigée depuis) constitue une **surface de contournement majeure** s'il reste téléchargeable ou présent sur disque :
- dans les anciennes **GitHub Releases** ou leurs anciens tags Git,
- dans les **artefacts GitHub Actions** (même avec `retention-days: 1`),
- dans un dossier temporaire ou `build/outputs/apk/**/release/` sur le **PC local**,
- ou dans `/sdcard` / `/data/local/tmp` sur un **téléphone**.

L'objectif est **zéro ancien APK signé conservé**, à la fois sur GitHub et en local.

---

## 2. Règles obligatoires dans GitHub Actions (`.github/workflows/release.yml`)

Chaque workflow de release doit impérativement respecter ces 4 règles :

1. **Single-Release Policy (`Prune older GitHub Releases`)** :
   - À chaque publication d'un nouveau tag `v*` (ou lors d'un déclenchement manuel `workflow_dispatch`), supprimer automatiquement toutes les anciennes releases `v*` **ainsi que leurs tags Git** (`gh release delete "$tag" --yes --cleanup-tag`).
   - Seule la **dernière release active** reste disponible sur GitHub.
2. **Interdiction absolue d'`actions/upload-artifact` pour les APK signés** :
   - Ne **jamais** ajouter d'étape `actions/upload-artifact` sur les APK release (même avec `retention-days: 1`), car cela laisse les binaires signés téléchargeables dans l'onglet *Actions* après la suppression de la release.
   - Donner `permissions: actions: write` au workflow et purger automatiquement tout artefact résiduel via :
     ```bash
     gh api "repos/${{ github.repository }}/actions/artifacts?per_page=100" --jq '.artifacts[].id' | while read -r id; do
       if [ -n "$id" ]; then
         gh api -X DELETE "repos/${{ github.repository }}/actions/artifacts/$id" || true
       fi
     done
     ```
3. **Destruction immédiate du keystore dans le runner** :
   - Toujours conserver une étape `rm -f /tmp/release.jks` avec `if: always()`.
4. **Time-Lock GitHub Environment** :
   - Ne jamais contourner ni supprimer le champ `environment:` (`production` sur `custos`, `CustosUltimus` sur `custos-ultimus`) qui impose le *Wait Timer* GitHub.

---

## 3. Règles obligatoires pour les agents IA sur le PC local

1. **Téléchargement → Vérification → Installation → Suppression immédiate** :
   - Tout APK téléchargé depuis une GitHub Release (ex. dans `scratch/`, `temp_release_download/`, `%TEMP%`, `Downloads/`) doit **obligatoirement** être supprimé immédiatement après `adb install -r` dans un bloc `try { ... } finally { Remove-Item ... -Recurse -Force }` — **même en cas d'échec ou d'appareil débranché**.
   - Privilégier le script `update_guardian_from_github.ps1` qui télécharge, vérifie le SHA-256 du certificat avec `apksigner`, installe, puis purge son dossier temporaire dans `finally`.
2. **Aucun APK release conservé dans `build/outputs/apk/`** :
   - Ne jamais laisser d'APK sous `**/build/outputs/apk/**/release/` (les builds locaux de contrôle doivent se limiter à `compile*Kotlin` / `process*Resources` / `lintVital*`, ou purger immédiatement tout APK généré).
3. **Zéro trace de clé privée sur `C:\`** :
   - Les fichiers `.jks`, `.keystore`, `keystore.properties` et `*-base64.txt` ne doivent exister **que sur clé USB externe (Cold Storage)**, jamais sur le disque interne `C:\`, jamais dans Git, jamais dans les variables d'environnement, jamais imprimés dans les logs ou transcripts.
4. **Aucune trace sur l'appareil Android** :
   - Ne laisser aucun `.apk` ou `.jks` dans `/sdcard/` ou `/data/local/tmp/`.

---

## 4. Commande PowerShell de vérification et purge Zéro-Trace

À exécuter par tout agent en fin de déploiement ou d'audit :

```powershell
# 1. Purger tous les dossiers temporaires d'APK release et sorties release Gradle
$purgePaths = @(
  "C:\Users\jo\Documents\Personnal_project\custos\app\build\outputs\apk\release",
  "C:\Users\jo\Documents\Personnal_project\custos\app\build\outputs\apk\me\release",
  "C:\Users\jo\Documents\Personnal_project\custos\app\build\outputs\apk\basic\release",
  "C:\Users\jo\Documents\Personnal_project\custos\guardian\build\outputs\apk\release",
  "C:\Users\jo\Documents\Personnal_project\custos\temp_release_download",
  "C:\Users\jo\Documents\Personnal_project\custos-ultimus\app\build\outputs\apk\me\release",
  "C:\Users\jo\Documents\Personnal_project\custos-ultimus\guardian\build\outputs\apk\release",
  "C:\Users\jo\Documents\Personnal_project\custos-ultimus\temp_release_download",
  "C:\Users\jo\Documents\Personnal_project\custos-studio\app\build\outputs\apk\basic\release"
)
foreach ($p in $purgePaths) {
  if (Test-Path $p) { Remove-Item -Path $p -Recurse -Force }
}

# Purger aussi tout sous-dossier scratch/*release* de l'agent courant
Get-ChildItem "C:\Users\jo\.gemini\antigravity\brain" -Directory -ErrorAction SilentlyContinue | ForEach-Object {
  $scratch = Join-Path $_.FullName "scratch"
  if (Test-Path $scratch) {
    Get-ChildItem $scratch -Recurse -Filter "*.apk" -ErrorAction SilentlyContinue |
      Where-Object { $_.FullName -match "custos|guardian|release" } |
      Remove-Item -Force -ErrorAction SilentlyContinue
  }
}

# 2. Vérifier qu'il reste 0 APK release Custos et 0 fichier keystore sur C:\
Get-ChildItem "C:\Users\jo\Documents\Personnal_project" -Recurse -Include "*release*.apk","*.jks","*.keystore","keystore.properties" -ErrorAction SilentlyContinue |
  Select-Object -ExpandProperty FullName
```

---

## 5. Couverture des 3 dépôts

| Dépôt | Workflow | Single-Release | Sans `upload-artifact` + Purge artefacts CI |
| :--- | :--- | :---: | :---: |
| **Custos Supremus** (`custos`) | `.github/workflows/release.yml` | ✅ | ✅ |
| **Custos Ultimus** (`custos-ultimus`) | `.github/workflows/release.yml` | ✅ | ✅ |
| **Custos Studio** (`custos-studio`) | `.github/workflows/release.yml` | ✅ | ✅ |
