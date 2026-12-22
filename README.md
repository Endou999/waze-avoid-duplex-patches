# Waze Avoid Duplex A86 (Morphe Patches)

Patch Morphe pour **Waze (`com.waze`)** qui évite automatiquement le tunnel à péage **Duplex A86** (tube Sud Vélizy ↔ A13 et tube Nord A13 ↔ Rueil-Malmaison) **tout en laissant `avoidTolls = false`** pour conserver toutes les autres autoroutes à péage (A10, A11, A13, A14, A6…).

## Fonctionnement
1. **Détection géométrique** : hooke `ActiveNavigationRouteNativeManagerBase.onRouteGeometryUpdatedJNI([B)` (nom JNI non obfusqué) et teste la distance point-à-segment entre la polyligne active et les deux tubes souterrains du Duplex A86 :
   - **Duplex A86 Sud** : `48.8022, 2.1643` (détection `350 m`, nogo BRouter `400 m`)
   - **Duplex A86 Nord** : `48.8518, 2.1523` (détection `350 m`, nogo BRouter `400 m`)
   - *(L'échangeur A13 en surface n'est pas couvert : aucun faux positif sur l'A13.)*
2. **Calcul du contournement local** : découpe la polyligne `~4 km` avant et après le tunnel et interroge **BRouter** (`profile=car-fast`, gratuit, sans clé API) avec les `nogos` des tubes. Repli hors-ligne sur D186 (Ouest) ou N118 (Est) si BRouter est indisponible.
3. **Injection silencieuse d'étape** : appelle `DriveToNativeManagerBase.p(...)` (`asWaypoint = true`, sans popup de confirmation ni pollution des récents) pour garder la destination finale et tous les autres péages intacts.
4. **Anti-boucle** : ignore si une étape est déjà active (`getWaypointsCount() > 0`), applique un cooldown de `30 s` et limite à `2` essais maximum par destination.

## Options du patch
- `avoidZones` : liste `Nom:lat,lon,rayonDetectionM,rayonNogoM` séparée par `;` (extensible à d'autres tunnels/péages).
- `showToast` : affiche une notification toast lorsqu'un contournement est activé (`true` par défaut).

## Compatibilité
- Conçu pour être utilisé en 2e dépôt à côté de `Forsigh/waze-patches` dans AutoMorph / Morphe Manager (aucun conflit de patch).
- Testé sur Waze `5.29.5.0` (compatible Morphe Patcher `2.9.0`).
