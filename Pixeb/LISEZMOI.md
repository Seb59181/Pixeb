# Pixeb — navigation pour le navigateur Tesla

Appli Android qui sert une page de navigation au navigateur de la Tesla, en passant par le partage de connexion du téléphone (même principe que TaaDa).

## Ce que fait la page (dans la Tesla)
- Carte plein écran (OpenStreetMap), thème nuit ou jour
- Recherche d'adresse et itinéraire guidé en français (OSRM) : prochaine manœuvre, heure d'arrivée, temps et km restants, recalcul si tu sors du trajet
- Vitesse en direct (GPS du téléphone) et panneau de limitation (OpenStreetMap), qui clignote en cas de dépassement
- Alertes radars fixes (OpenStreetMap) à 300–1000 m
- Bornes de recharge autour de la carte (Superchargeurs en rouge)
- Météo du moment (Open-Meteo)
- Signalements : police, accident, danger, bouchon, travaux, radar mobile (gardés 2 h, sur ce navigateur seulement)
- Favoris, trajets récents, lanceur d'applis web (YouTube, Spotify, Deezer, Netflix, Waze, Home Assistant…)
- Appui long sur la carte : itinéraire vers ce point. Bouton « Simuler le trajet » pour tester à l'arrêt.

## Construire l'APK
**Option A : Android Studio**
Fichier → Ouvrir → dossier `Pixeb`, puis Build → Build APK(s).

**Option B : GitHub, sans rien installer**
Crée un dépôt GitHub, mets-y le contenu du dossier et pousse-le. L'onglet *Actions* construit l'APK : il est dans l'artefact « Pixeb-apk ».

## Utilisation
1. Installe l'APK sur le téléphone, autorise la position et les notifications.
2. Active le partage de connexion Wi-Fi du téléphone et connecte la Tesla dessus.
3. Dans Pixeb, appuie sur **Démarrer**.
4. Dans le navigateur de la Tesla, tape l'adresse affichée (ex. `http://192.168.43.1:8080`) et mets-la en favori.

## Limites
- Pas de projection Android Auto (ça demanderait de réimplémenter le protocole Android Auto, comme TaaDa).
- Les signalements ne sont pas partagés entre conducteurs : il faudrait un serveur.
- Les serveurs publics gratuits (OSRM, Nominatim, Overpass) peuvent être lents ou limités. C'est suffisant pour un usage perso.
- Android peut changer l'adresse IP du partage de connexion : l'appli affiche toujours l'adresse actuelle.
