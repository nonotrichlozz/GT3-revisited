# GT3 Duo : la carte et les compteurs sur le second écran

Version modifiée de GT3 Revisited pour les consoles Android à deux écrans. Pendant une course, l'écran du bas
affiche le rétroviseur, le circuit, le compte-tours, la vitesse, le rapport, le tour, la place, les temps (meilleur,
dernier, tour en cours) et l'usure des pneus. Tout cela disparaît alors de l'écran du haut. Seuls les messages de
passage y restent (décompte, temps intermédiaires, WRONG WAY, FINISH).

Le rétroviseur est le même dans toutes les vues, y compris les vues extérieures (le jeu d'origine ne l'affiche qu'en
vue intérieure).

## Sur l'écran du bas

- **Toucher** : bascule entre le tracé net et la mini-carte d'origine du jeu.
- **Appui long** : désactive le second écran (tout revient en haut), puis le réactive.

Il suit la langue de la console (français ou anglais) et l'unité de vitesse du jeu (km/h ou mph).

## Le fond

Des vagues animées, dessinées par l'appli (aucun fichier). Entre deux courses (dans les menus) :

- **Toucher le fond** : change la couleur (bleu, rouge, vert, violet, gris).
- **MA PHOTO OU VIDÉO** : choisir une image, un GIF ou une petite vidéo de la console (la liste des fichiers s'ouvre
  sur l'écran du haut). La vidéo tourne en boucle, sans son.
- **VAGUES** : revenir aux vagues.

Pendant la course, le fond est assombri pour garder les compteurs lisibles.

## Installer

1. Sur GitHub, onglet **Actions**, ouvrir **GT3 Duo APK**, puis la dernière exécution réussie.
2. En bas de la page, télécharger **gt3-duo-apk** (il faut être connecté à GitHub), dézipper, installer
   `gt3-duo.apk`.
3. L'appli s'appelle **GT3 Duo** et s'installe à côté de l'officielle. Lui redonner la même image du jeu
   (**Open disc image**).

Pour garder la même carrière dans les deux applis : **Settings → Disc & saves → Save folder**, et choisir le même
dossier dans chacune. Ne pas jouer avec les deux en même temps.

## À savoir

- La clé de signature est gardée dans le cache GitHub Actions. S'il reste 7 jours sans servir, la prochaine APK
  aura une autre clé : il faudra désinstaller GT3 Duo avant de l'installer. Avec un **Save folder**, la carrière
  reste dans son dossier.
- Branchée à une télé, c'est la télé qui peut recevoir ce tableau de bord à la place du jeu : ce cas n'est pas
  prévu pour l'instant, utiliser alors l'appli officielle.
- Seulement pendant les courses jouées (pas les replays ni les démos), et pas en écran partagé à deux joueurs.

## Dans le code

`src/platform/second_screen.*` (pont vers Android), `src/app/screen_race_second.cpp` (données de course),
`android/app/src/main/java/org/gt3revisited/gt3r/SecondScreen.java` (affichage), `-Pduo` dans
`android/app/build.gradle`, `.github/workflows/duo-apk.yml`.
