# Project layout and dependency audit

## Scope

Read-only inventory of the tracked Beta tree at decc882e. The existing working
checkout contains unresolved merges and user edits. It was left untouched.

## Findings

- The repository contains 11 Maven modules declared in the root POM. Module
  paths are part of the build contract. The application depends directly on the
  recovery core, base plugins, base, strategy SDK and card SDK.
- The card SDK depends on the base and plugin SDK. The strategy SDK depends on
  the base and card SDK. The base plugins depend on the corresponding SDKs.
- Root release scripts have direct references in tests, documentation, runtime
  code and automation. For example, the release script is referenced by 22
  tracked files, release-channel.json by 20, and hs_cards.db by 16.
- Sixteen groups of tracked files have identical Git content. Several are
  intentionally replicated Maven wrappers, wrapper properties, licenses and
  module test resources. Identical content alone is insufficient grounds for
  deletion.
- The app module contains 946 files under src, 11 documentation files and 12
  artifact files. Its documentation and historical evidence have different
  owners and should be reviewed for consolidation.
- The standalone user-strategy-plugins tree includes a tracked
  dependency-reduced-pom.xml and a nested WeightHanderStrategy project. Check
  external consumers and packaging before changing its location.
- Machine-specific paths occur in release code, tests and historical evidence.
  Review live dependencies separately from recorded incident evidence.

## Migration boundaries

1. Inventory paths and ownership. Mark each item as source, configuration,
   generated output, fixture, historical evidence or user-owned data.
2. Review module grouping as a separate migration. Update root module entries,
   parent paths, script lookups, CI, packaging and test consumers together.
   Preserve stable entry points or provide verified compatibility wrappers.
3. Consolidate genuinely shared build helpers after testing standalone module
   builds and the root reactor. Preserve license obligations and fixture
   identity. Review tracked generated files before removing any.
4. Consolidate operational documentation and evidence by owner. Keep test
   fixtures close to their consuming tests and retain provenance for historical
   evidence. Use the documentation index for navigation.
5. Run focused dependency/path tests and the full channel release selector.
   Any executable migration also requires the canonical Beta release and
   separate online verification. Preserve Stable and user data.

## Ownership and next step

The documentation pass is published. Code, build and configuration moves need
an implementation worker responsible for the whole-project dependency migration.
No existing same-level worker was explicitly assigned this scope at the time of
the audit. The secretary preserved the conflicted checkout and did not modify
executable files. Begin with the path inventory and a small reversible migration
of build helpers, then assess module grouping.
