# Problem-resolution closeout

Issue: Beta narrow-window daily statistics labels are clipped · 2026-12-08 · #1
Date: 2026-12-08
Status: OPEN — deployed visual verification and the online gate remain with the release secretary after the current match

Investigation and cause: PASS — the supplied v4.16.957 screenshot shows the two-column labels and values rendered on one line inside the 280px window; the longest Chinese labels exceed their cells. Source confirms both panes share the same daily snapshot and the window floor is 280px.

Fix: PASS — `main.fxml` now stacks each value under a concise daily label in a wrapping cell, reserves the Control reset-icon column, and allocates 46px rows. Counter logic and channel behavior were not changed.

Verification: PASS — reactor focused tests passed (13/13: MainLayoutTest 3, MainStatisticsSnapshotTest 7, BuildChannelUiContractTest 3); `BetaSelectorCommand.Tests.ps1` passed; `git diff --check` passed. Layout test parses both actual FXML grids and checks the 280px FXML/WindowUtil floor, cells, wrapping, values, rows, and columns. Screenshot-style values format as 71.3%, 14h38m, 4214 XP, and 4.79 XP/min when five XP lack a valid timing interval. The rate and duration use the same exact completed-game seconds; the rate uses only XP from games with valid timing. The actual hidden daily `timedExperience` was not inspected, and no runtime/UI visual check was run.

Future prevention: PASS — retain stacked, width-flexible statistic cells in both panes and keep daily scope in every label; the UI contract must cover the app's minimum width.

Prevention enforcement: PASS — test: `MainLayoutTest.daily statistics cells fit and wrap within the minimum application width` checks the actual FXML structure and controller width floor; `BuildChannelUiContractTest` asserts the release selector includes both layout and channel contracts.
