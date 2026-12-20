<div align="center">

<img src="docs/icon.svg" alt="" width="96">

# Tenant Leak Detector

**Repère le code Java qui peut montrer ou modifier les données d'un autre client, dans une application multi-tenant avec Hibernate.**

[Installation](#installation) · [Utilisation](#utilisation) · [Règles](#règles) · [Limites](#limites)

[![build](https://github.com/mazy06/tenant-leak-detector/actions/workflows/build.yml/badge.svg)](https://github.com/mazy06/tenant-leak-detector/actions/workflows/build.yml)
[![version](https://img.shields.io/github/v/release/mazy06/tenant-leak-detector?label=version)](https://github.com/mazy06/tenant-leak-detector/releases/latest)
![Java 17+](https://img.shields.io/badge/Java-17%2B-orange)
![Hibernate · Spring Data](https://img.shields.io/badge/Hibernate%20%C2%B7%20Spring%20Data-59666C)
![macOS · Windows · Linux](https://img.shields.io/badge/macOS%20%C2%B7%20Windows%20%C2%B7%20Linux-lightgrey)
[![Licence MIT](https://img.shields.io/badge/licence-MIT-lightgrey)](LICENSE)

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/rapport-sombre.png">
  <img src="docs/rapport-clair.png" alt="Rapport listant les fuites possibles entre tenants" width="850">
</picture>

[Application de bureau](https://github.com/mazy06/tenant-leak-detector/releases/tag/desktop-1.1.0) · [Code signing policy](CODE_SIGNING.md)

</div>

## Pourquoi

Quand plusieurs clients partagent la même base, une seule requête sans condition suffit à mélanger leurs données. `@Filter` et `@TenantId` aident, mais ils ont des trous : le SQL natif n'est jamais filtré, et un `@Filter` ne s'applique pas à `findById`.

La sécurité par ligne de PostgreSQL (RLS) est prise en compte : une table protégée par une politique active ne donne plus d'alerte sur ses requêtes.

L'outil lit ton code source et tes migrations, sans le lancer ni se connecter à une base, et montre les endroits à vérifier.

## Installation

Il faut Java 17 ou plus. Télécharge `tenant-leak-detector.jar` depuis la [dernière version](https://github.com/mazy06/tenant-leak-detector/releases/latest), ou en ligne de commande :

```bash
curl -LO https://github.com/mazy06/tenant-leak-detector/releases/latest/download/tenant-leak-detector.jar
```

Ce fichier fonctionne seul, sur macOS, Windows et Linux.

## Utilisation

```bash
java -jar tenant-leak-detector.jar ~/mon-projet
```

Pour essayer tout de suite, le dossier `examples` contient du code volontairement fautif :

```bash
java -jar tenant-leak-detector.jar examples --format html --output rapport.html
```

Le champ du tenant est reconnu s'il s'appelle `tenantId`, `organizationId` (ou `orgId`), `organisationId`, `companyId`, `accountId` ou `workspaceId`, ou s'il porte `@TenantId`. Sinon, indique-le :

```bash
java -jar tenant-leak-detector.jar ~/mon-projet --tenant clientId --shared Country,Currency
```

| Option | Effet |
|---|---|
| `--tenant NOMS` | Noms du champ qui désigne le tenant |
| `--shared NOMS` | Entités communes à tous les tenants |
| `--since REF` | N'affiche que les fichiers modifiés depuis une branche ou un commit Git |
| `--format F` | `text` (par défaut), `html`, `json` ou `github` |
| `--output FICHIER` | Écrit le rapport dans un fichier |
| `--fail-on N` | Code de sortie 1 à partir de `high` (par défaut), `medium`, `low`, ou `never` |
| `--ignore REGLES` | Règles à ignorer, séparées par des virgules |

### Dans GitHub Actions

Avec `--format github`, les problèmes apparaissent directement sur les lignes de la pull request.

```yaml
- uses: actions/checkout@v4
  with:
    fetch-depth: 0
- run: curl -sSLO https://github.com/mazy06/tenant-leak-detector/releases/latest/download/tenant-leak-detector.jar
- run: java -jar tenant-leak-detector.jar . --since origin/main --format github
```

### Ignorer une règle

Ajoute un commentaire dans la méthode, ou juste au-dessus :

```java
// tenant-ignore TL005 : purge lancée par l'administrateur
@Modifying
@Query(value = "delete from audit_log where created_at < :limit", nativeQuery = true)
int purge(Instant limit);
```

## Règles

| Règle | Niveau | Problème |
|---|---|---|
| TL001 | Faible | Entité liée à un tenant, mais sans identifiant de tenant |
| TL002 | Moyen | Entité avec un tenant, mais sans `@TenantId` ni `@Filter` |
| TL003 | Élevé | `@Filter` jamais activé |
| TL004 | Faible | Valeur unique pour tous les tenants confondus |
| TL005 | Faible à élevé | SQL natif sans condition sur le tenant |
| TL006 | Faible à élevé | Requête HQL, Criteria ou QueryDSL, ou méthode Spring Data, sans tenant sur une entité non protégée |
| TL007 | Moyen ou élevé | Chargement par identifiant sans contrôle du tenant |
| TL008 | Moyen ou élevé | `findAll`, `count` ou `deleteAll` sur toutes les lignes |
| TL009 | Moyen ou élevé | Cache dont la clé ne contient pas le tenant |
| TL010 | Élevé | Politique PostgreSQL (RLS) créée, mais inactive |
| TL011 | Moyen | Politique PostgreSQL sans `FORCE` : le propriétaire de la table la contourne |

Le niveau dépend de la portée : une écriture sans aucune limite est élevée, une lecture limitée par un identifiant est faible.

## Limites

- C'est une aide à la relecture, pas une preuve : un rapport vide ne garantit pas l'absence de fuite.
- Un contrôle fait dans une autre méthode n'est pas vu et peut donner une fausse alerte.
- Les politiques PostgreSQL sont lues dans les fichiers SQL, XML et YAML du projet, dans l'ordre de leurs noms. Celles créées à la main dans la base sont inconnues.
- Les requêtes SQL construites par morceaux et les `Specification` de Spring Data ne sont pas analysées.
- Seul le code Java est lu, pas Kotlin.

## Développement

```bash
mvn package
```

Le résultat est `target/tenant-leak-detector.jar`.

## Licence

[MIT](LICENSE)
