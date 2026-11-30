function Get-FocusedTestSelector {
    param([Parameter(Mandatory = $true)][string]$Channel)

    $channelName = $Channel.Trim().ToLowerInvariant()
    if ($channelName -eq 'releasecandidate') { $channelName = 'release-candidate' }
    if ($channelName -notin @('beta', 'release-candidate')) {
        throw "Focused regression selector is not defined for channel '$Channel'"
    }

    # The Beta selector remains the authoritative superset. RC filters only the
    # tests whose expected behavior intentionally differs by deployment channel.
    $betaTests = @(
        'AbstractLogListenerTest', 'CardTimingPolicyTest', 'CardIdentityCoverageTest', 'ParsedCardActionFactoryTest',
        'MonteCarloTreeNodeDeferredActionTest', 'MctsReplayTraceTest', 'MctsRootDecisionTelemetryTest', 'MctsRoundScreenshotTest',
        'SurrenderPolicyTest', 'MandatoryRankSurrenderRecoveryPolicyTest', 'MandatoryRankSurrenderGuardTest', 'GameUtilSurrenderGuardTest',
        'ScreenWatchdogTest', 'ScreenStateRecoveryTest', 'ScreenStateRoiSelectorTest', 'ScreenRecoveryFocusRetryPolicyTest',
        'UnknownStateScreenshotTest', 'TurnEndActionGuardTest', 'PirateDemonHunterMctsExperimentModelTest',
        'PirateWarriorMctsGoldenScenarioTest', 'PirateWarriorMctsModelTest', 'PirateWarriorOfflineReplayTest',
        'ElementalMageMctsStrategyTest', 'WildOnlyMctsStrategyModeTest', 'CasualStrategyCatalogRankPolicyTest',
        'DebugRunLeaseTest', 'DebugRunHardCapSupervisorTest', 'DebugRunUiContractTest', 'BuildChannelUiContractTest',
        'ActionDispatchGateTest', 'LifecycleTraceTest', 'NoProgressWatchdogTest', 'BetaPowerLogNoProgressRestartPolicyTest',
        'IdleWatchdogRestartLaunchIntegrationTest', 'MulliganRankDispatchBarrierTest', 'RankEligibilityPolicyTest',
        'CurrentRankDetectorCancellationTest', 'NeverSurrenderPolicyTest', 'BetaNeverSurrenderOverrideTest',
        'MulliganRankPreflightTest', 'StartupModeEntryDispatchPolicyTest', 'StuckScreenUnblockCallsiteIntegrationTest',
        'TerminalResultDismissalFixtureTest', 'TerminalResultSequenceControllerTest', 'TerminalCleanupIncidentFixtureTest',
        'GameResultScreenshotTest', 'ResultPageEvidencePolicyTest', 'CardBackRewardOverlayRecoveryTest',
        'EventQuestOverlayRecoveryPolicyTest', 'StartupQuestOverlayDismissPolicyTest', 'BetaStartupFailureRecoveryPolicyTest',
        'LiveMissingGameRecoveryPolicyTest', 'MissingGameRestartDispatchTest', 'MouseUtilFocusGateTest',
        'SeasonRankAwardRecoveryDispatchTest', 'MatchmakingGuardPolicyTest', 'MatchmakingSearchRecoveryTest',
        'MatchmakingDialogRecoveryPolicyTest', 'BetaCandidateScreenWatchdogTest', 'BetaCandidateScreenRecoveryIntegrationTest',
        'BetaCandidateRestartFencePolicyTest', 'ScreenRecoveryCaptureAuthorityTest', 'StartupDeckModeNavigationIntegrationTest',
        'TournamentModeConfirmationTest', 'DeckSelectionDispatchPolicyTest', 'DeckSelectionInputPermitTest',
        'RuntimeSelectionSnapshotTest', 'DeckStrategyManagerSelectionTest', 'InstanceIdentityIsolationTest',
        'ScheduleOverrideLogGateTest', 'StartupRunWindowTest', 'WorkTimeJitterTest', 'WorkTimeRuleSetTest',
        'WorkTimeRuleTest', 'GlobalHotkeyListenerTest', 'UiLogFormatterTest', 'DailySummaryStoreTest',
        'DurableTelemetryArchiveTest', 'RecordDaoGameNumberTest', 'GameExecutionTelemetryTest',
        'MainStatisticsSnapshotTest', 'BetaSelectorCommandPolicyTest', 'BetaSelectorCommandIntegrationTest',
        'BetaSelectorRuntimeSelectionApplyPolicyTest', 'BetaManualTestStartConsumerTest',
        'BetaManualTestDeckSelectionPermitTest', 'StartupInputReadinessTest'
    )
    if ($channelName -eq 'beta') { return ($betaTests -join ',') }

    $channelFilteredClasses = @(
        'BetaCandidateScreenRecoveryIntegrationTest',
        'LifecycleTraceTest',
        'ScreenWatchdogTest',
        'MandatoryRankSurrenderRecoveryPolicyTest'
    )
    $rcTests = @($betaTests | Where-Object { $_ -notin $channelFilteredClasses })

    # These methods assert Beta's independent missing-game monitor/generation
    # behavior. Keep every other LifecycleTraceTest method in RC coverage.
    $rcLifecycleMethods = @(
        'fixedDelayMonitorProbeSurvivesObservationFailure',
        'betaPowerLogQueueFenceLetsVerifiedCurrentSessionSupersedeStaleIntentButKeepsFreshQueueVeto',
        'authoritative handoff rebases a pre-transport missing observation and keeps the 120 second boundary',
        'betaMissingGameContinuationRunsWhileSharedPoolIsSaturatedButRcRemainsQueued',
        'automaticPauseStartupRemainsObservableButManualPauseDoesNot',
        'scheduledDeadlineCallbackReachesFinalDispatchAfterUnverifiedMonitorUpdate',
        'freshStartupHandoffActivityCannotDeferBetaRecoveryPastMissingGameGrace',
        'hardCapStoppedGuardianStateRequiresMatchingLineageAndDeployment',
        'missingGameDeadlineSurvivesAnIndependentBlockedObservationAndCanBeCancelled',
        'productionDeadlineFinalDispatchRunsWhileObservationIsBlockedAndKeepsSafetyFences',
        'startupRecoveryGraceDefersOptionalRecoveryOnlyDuringTheGraceWindow',
        'noClientRecoveryDoesNotInvokeUncorrelatedNativeDialogProbe',
        'betaMissingGameDeadlineUsesIndependentSchedulerAndRcDoesNotArmIt',
        'betaStartupFailureMonitorRunsWhileSharedPoolIsSaturatedButRcRemainsQueued',
        'staleDeadlineCallbackCannotDispatchAfterCancelAndRearm',
        'queuedOldStarterRetryCannotTransportAfterBetaRestartInvalidatesItsGeneration'
    )

    # RC retains all channel-neutral watchdog checks, excluding only the Beta
    # rank-screen's 3-second timing expectation (RC intentionally settles at 5s).
    $rcScreenWatchdogMethods = @(
        'casual mandatory rank watchdog exits without capture or surrender recovery',
        'deck selection start button fixture has a visible enabled control signature',
        'authoritative active gameplay is recognized from the watchdog state',
        'beta off routes active-game unknown OCR through exact upstream behavior',
        'unknown OCR during authoritative active gameplay resumes normal gameplay',
        'won result page stops surrender and records win',
        'capture failure is explicit and stops surrender',
        'result observation requires accepted dismissal postcheck before success',
        'mandatory surrender initial probe bypasses stuck threshold but remains cooldown bounded',
        'upstream screen watchdog remains available when beta recovery is off',
        'lost result page stops surrender and records loss',
        'timing gate waits until repeated action threshold',
        'screen probes remain cooldown bounded after retry threshold',
        'watchdog uses local OCR even when PaddleX is selected',
        'mandatory surrender post-click probe bypasses only the global cooldown',
        'unknown screen stops surrender without pausing bounded recovery',
        'beta active gameplay extension is selected only when switch is enabled',
        'capture failure during authoritative active gameplay resumes normal gameplay',
        'cancelled OCR stops surrender without pausing'
    )

    # RC preserves the full mandatory-rank safety policy suite except the
    # Beta-only 3-second settings settle boundary; RC's expected boundary is 5s.
    $rcMandatoryRankMethods = @(
        'fresh confirmation modal over mulligan or board authorizes only the final surrender click',
        'live rank three board colors cannot be mistaken for settings or authorize surrender',
        'gameplay visual alone and terminal OCR never authorize the fallback',
        'each confirmed screen selects only its next surrender control',
        'mandatory rank retry budget is finite and cannot restart in new batches',
        'rank six confirmed mulligan image can only open settings and keeps normal actions blocked',
        'authoritative Mulligan with incident-level hand evidence opens settings without requiring hero visibility',
        'exact transition screenshot stays on settings step until modal appears',
        'settings overlay at surrender target permits only the settings surrender step',
        'rank eight unknown OCR with authoritative live turn and real board image opens settings only',
        'unknown rank surrender screens stay observe-only and diagnostic cadence is bounded',
        'fresh settings overlay visual overrides mulligan background only when all menu buttons are present',
        'historical rank four mulligan confirmation screenshot selects only the affirmative control',
        'transient mulligan emote masking banner uses authoritative card signature before OCR',
        'surrender accept target remains inside affirmative button and outside continue button',
        'uncertain mandatory rank surrender must stay in recovery',
        'terminal OCR wins over settings overlay and settings-looking colors without panel remain unknown',
        'mandatory rank recovery uses mulligan visual when general beta recovery toggle is off',
        'ordinary strategy surrender retains existing recovery behavior',
        'mulligan phase without confirmed local input or positive visual remains fail closed',
        'cooldown scheduler ticks do not consume mandatory rank inspection retry budget',
        'unknown screen can only be observed and never dispatches a guessed coordinate',
        'authoritative mulligan beats settings OCR alone but fresh overlapping settings overlay allows surrender',
        'failed capture keeps mandatory fence retryable through bounded window and live game fence'
    )

    $rcTests += 'LifecycleTraceTest#' + ($rcLifecycleMethods -join '+')
    $rcTests += 'ScreenWatchdogTest#' + ($rcScreenWatchdogMethods -join '+')
    $rcTests += 'MandatoryRankSurrenderRecoveryPolicyTest#' + ($rcMandatoryRankMethods -join '+')
    return ($rcTests -join ',')
}
