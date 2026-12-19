# Telemetry archive

## What is retained

The app keeps an append-only local outbox under `%LOCALAPPDATA%\Hearthstone Script\telemetry-archive` (or `~/.local/share/Hearthstone Script/telemetry-archive` when `LOCALAPPDATA` is unavailable). This is outside versioned runtime folders and the 30-day diagnostic-cleanup roots. The archive has no age-pruning code; its retention is indefinite, exceeding the two-calendar-year minimum.

The `games/<channel>/<telemetry-ID-hash>/` files contain immutable revisions with only one completed game's requested metrics: source SQLite row ID and stable telemetry ID, Pacific date, strategy name, surrender flag, win flag, execution seconds, XP, and timed XP. The telemetry ID is persisted on each game row and remains stable if the row is edited; newly inserted rows get random IDs, so SQLite can reuse row IDs without colliding with archived games. Legacy rows receive a deterministic ID from their original SQLite row ID and start timestamp, so re-migrating the same pre-feature backup reproduces the same identities. A metric correction appends a revision under the same identity; replay of the latest data is idempotent, and aggregates use only the highest revision for each game. Prior revisions remain retained. `snapshots/<channel>/<date>/<reset epoch>/` stores daily aggregate checkpoints. The archive does not include account names, opponent data, card data, or raw logs. `Clear Today` appends a new summary epoch and never removes game contributions.

At app startup, existing SQLite records and loaded daily summaries are backfilled idempotently. Each completed game is also written to the outbox. If a local write fails, the record/database remains available and startup replay retries it. The remote sync acknowledgement file is only a cache: every run compares all local files against the remote Git tree, so missing remote files are recovered even when an acknowledgement is stale.

## Private GitHub sync

The default destination is `HaozhanSun/Hearthstone-Telemetry-Archive`, branch `main`, directory `telemetry-archive/`. The app uses the user's existing `gh` CLI keyring session; no token is stored in source or config. Before upload, it verifies the repository is private and its default branch is `main`. The client exposes only metadata/read/create operations. It creates immutable, content-addressed paths, never updates an existing file, deletes a file, or force-pushes. A path collision with different content fails closed. Offline, permission, repository-visibility, or branch errors leave the local outbox untouched and log a retryable pending state; next startup or later telemetry activity retries.

GitHub Free does not allow repository ruleset protection for this private repository. The app's uploader verifies that the destination is private and uses `main`, reads the complete Git tree, and compares Git blob hashes for exact content. Missing files are added in bounded Git Data tree/commit batches; `refs/heads/main` is updated only with `force=false`. If another writer advances `main`, the update fails as non-fast-forward, the uploader rereads the tree, accepts identical concurrent files, and retries only still-missing paths. Existing different content fails closed. The local append-only outbox remains the recovery source. Owner-side deletion or history rewriting on GitHub cannot be prevented by the current plan; it does not affect the local copy.

Each batch logs its verified, missing, and committed counts under `TELEMETRY_ARCHIVE_REMOTE_SYNC_PROGRESS`. The uploader performs no per-file Contents API reads/writes. It refuses an incomplete/truncated Git tree response rather than making deletion or overwrite decisions from partial data.

## One-time safe backfill

1. Install a release containing the archive change. No historical data is added to a source-code branch.
2. Confirm authentication without displaying a token: `gh auth status --hostname github.com`.
3. Start the app normally. Startup backfills the current runtime's `statistics.db` and `daily-summary.properties`, then asynchronously syncs requested-metrics-only per-game and daily aggregate files to the private archive. Files contain no account/opponent/card data or raw logs. This worker did not run this step or upload live records.
4. Check logs for `TELEMETRY_ARCHIVE status=backfilled` and `TELEMETRY_ARCHIVE_REMOTE_SYNC status=uploaded`. On `status=pending`, keep the local outbox and retry on next app startup or after the next completed game; do not copy the runtime DB or credentials to GitHub.

To verify local archive content, inspect only the generated JSON under the local outbox. Do not commit runtime outbox files to the source repository.
