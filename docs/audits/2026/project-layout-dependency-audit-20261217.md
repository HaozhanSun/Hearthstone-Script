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

## First migration package

The following dependency inventory identifies a small, reversible starting
point. The current root entry points must remain available until their external
consumers have been checked.

| Current file | Proposed implementation home | Known consumers |
| --- | --- | --- |
| build-path-utils.ps1 | tools/release/internal/ | build-and-deploy.ps1; BuildAndDeployVersion.Tests.ps1 |
| build-version-utils.ps1 | tools/release/internal/ | build-and-deploy.ps1; BuildAndDeployVersion.Tests.ps1 |
| beta-deployment-process-utils.ps1 | tools/release/internal/ | build-and-deploy.ps1; BetaDeploymentProcessStop.Tests.ps1, including a source-text assertion |
| paddlex-config-utils.ps1 | tools/release/internal/ | build-and-deploy.ps1; PaddleXConfigContract.Tests.ps1 |

A migration must update the tests that inspect exact source text, and test
both the public entry points and the new implementation paths. Verify physical
path resolution on Windows, including junctions and paths containing spaces.
Keep deployment, shortcut synchronization and release-candidate promotion
entry points stable. The application also references refresh-strategy-plugin.ps1
by name, so its packaged runtime location needs a separate compatibility review.

## Module dependency map

The root POM declares these modules. The arrows show direct internal Maven
dependencies from each module's POM.

| Module | Direct internal dependencies |
| --- | --- |
| hs-script-base | none |
| hs-script-recovery-core | none |
| hs-script-plugin-sdk | hs-script-base |
| hs-script-card-sdk | hs-script-base, hs-script-plugin-sdk |
| hs-script-strategy-sdk | hs-script-base, hs-script-card-sdk |
| hs-script-base-card-plugin | hs-script-card-sdk, hs-script-strategy-sdk |
| hs-script-base-strategy-plugin | hs-script-strategy-sdk |
| hs-script-app | hs-script-recovery-core, hs-script-base-strategy-plugin, hs-script-base-card-plugin, hs-script-base, hs-script-strategy-sdk, hs-script-card-sdk |
| hs-script-offline-e2e | hs-script-recovery-core |
| hs-card-plugin-template | hs-script-strategy-sdk, hs-script-card-sdk |
| hs-strategy-plugin-template | hs-script-strategy-sdk |

Any module relocation needs a coordinated change to the root module entries,
parent paths, standalone build wrappers, CI, packaging and tests. Run a clean
root reactor and relevant standalone builds before the release gate. Verify
tracked source/resource identities and fixture references after each move.
