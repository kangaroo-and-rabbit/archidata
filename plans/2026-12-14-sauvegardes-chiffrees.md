# Sauvegardes chiffrées (I-02)

Constat de l'audit : les archives de `BackupEngine` sont en clair (toute la base, `@DataNotRead` compris).
Décision de l'utilisateur : chiffrement asymétrique ; le serveur n'a que la clé publique, la clé privée reste
hors ligne (clé USB) et ne sert qu'à restaurer. Une paire de clés par déploiement, commune à toutes les
applications qui utilisent `BackupService`.

## Choix

- **Format age v1, destinataires X25519.** `age -d -i key.txt archive.tar.gz.age > archive.tar.gz` restaure avec
  l'outil standard ; pas de format maison.
- **Bibliothèque Jagged** (`com.exceptionfactory.jagged:jagged-x25519` 1.0.0, Apache 2.0) : implémentation Java
  d'age, maintenue, uniquement la cryptographie du JDK (pas de BouncyCastle). Aucune cryptographie écrite à la main.
- **Flux** : `tar → gzip → age → fichier` ; l'archive en clair n'est jamais écrite sur le disque, même en
  fichier temporaire. Nom : `<base>_<séquence>.tar.gz.age`.
- **Configuration** : `BACKUP_AGE_RECIPIENTS` (clés `age1...` séparées par virgules ou blancs) et/ou
  `BACKUP_AGE_RECIPIENTS_FILE` (format `age -R`), réunies ; plusieurs destinataires possibles (deux clés USB).
  Ce sont des clés publiques : pas de `SecretReader`. Clé invalide ou clé privée donnée par erreur : le démarrage
  échoue, sans écrire la clé dans le message.
- **Sans destinataire** : archives en clair comme avant, WARN au démarrage de `BackupService`. Aucun déploiement
  existant n'est cassé.

## Ce qui relit une archive, sans clé privée

| Usage | Solution |
|---|---|
| liste, rétention, chaîne de restauration, date de la dernière complète, espace libre, page d'admin | noms et tailles seulement |
| `.sha256` | somme du fichier chiffré : vérifiable sans clé (`sha256sum -c`) |
| `storeDeltaIfChanged` (delta identique jeté) | sommes du dernier delta écrit gardées **en mémoire** (flux clair + fichier) ; jamais sur le disque. Coût : le premier delta après un redémarrage est toujours gardé (un fichier de plus) |
| archives d'origine incertaine, restauration | demandent la clé, voir ci-dessous |

Aucun index en clair n'est écrit. Reste visible : noms (base, dates, type complète/delta/partielle, date de la
complète d'un delta), tailles, dates de modification, somme du fichier chiffré.

## Restauration

La clé privée n'est jamais configurée sur le serveur.

1. **Hors ligne (recommandé)** : copier l'archive, `sha256sum -c`, `age -d -i key.txt`, puis `restoreFile` sur
   l'archive en clair, et effacer celle-ci.
2. **À la volée** : un outil de restauration passe le contenu de `key.txt`, lu sur la clé USB au moment voulu, à
   `BackupEngine.setRestoreIdentities` ; il reste en mémoire. `restoreLatest` vérifie d'abord que la clé ouvre toutes
   les archives de la chaîne.

Sans clé, une archive `.age` lève une `IOException` avant toute écriture. Pas de route de restauration dans
`BackupService` ni `BackupResource` (inchangé).

Pourquoi pas une clé privée sur le serveur, même protégée : une intrusion qui lit les archives lirait aussi la
clé, et le chiffrement ne protégerait plus que contre la fuite de la copie hors serveur.

## Non retenu

- Index en clair des sommes pour `storeDeltaIfChanged` : il dirait quels deltas ont le même contenu ; la
  mémoire suffit, un fichier de plus par redémarrage est négligeable.
- Chiffrement symétrique avec mot de passe (scrypt) : le serveur aurait le secret.
- Indicateur « chiffré » dans `BackupArchive` (page d'admin) : le nom le dit, l'API ne change pas.

## Non vérifié

L'outil `age` n'est pas installé sur la machine de développement : le test
`TestBackupEncryption.testTheAgeCommandDecryptsTheArchive` s'exécute seulement s'il est dans le `PATH`
(`trizen -S --needed age`). Les autres tests déchiffrent avec Jagged lui-même.

## Migration des applications (karoto d'abord)

1. Monter archidata.
2. Hors ligne : `age-keygen -o key.txt`, deux copies sur deux clés USB (ou deux paires, deux destinataires).
3. Mettre la ligne `age1...` dans `BACKUP_AGE_RECIPIENTS`, ou monter un fichier et donner
   `BACKUP_AGE_RECIPIENTS_FILE`.
4. Vérifier au démarrage l'INFO « Backups encrypted with age for N recipient(s) » (et plus de WARN).
5. Lancer une sauvegarde depuis la page d'admin, copier l'archive et tester la restauration avec la clé.
6. Les anciennes archives en clair restent jusqu'à ce que la rétention les retire ; les effacer à la main si
   besoin.
