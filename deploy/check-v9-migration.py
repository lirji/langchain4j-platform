"""从本轮 Surefire 用例生成故障证据索引。任何缺失、跳过或重复的用例均阻止通过。"""
from pathlib import Path
import hashlib
import json
import sys
import os
import xml.etree.ElementTree as ET

CASES = {
    "F01": ["JdbcIngestionContentDedupTest.failedInsertRollsBackGuardAndCandidateReadIsBoundedAndIgnoresDeletedJobs",
            "JdbcIngestionContentDedupTest.snapshotRaceRejectsStaleCheckAndIdempotentReplayDoesNotAdvanceGeneration"],
    "F02": ["PreparedIngestionRecoveryTest.lostLeaseAfterObjectWriteCannotBindOrStartAnySink",
            "ObjectStorageIngestionPreparedStoreTest.rejectsReplayAcrossEmbeddingModels",
            "ObjectStorageIngestionPreparedStoreTest.rejectsWrongJobSchemaHashTruncationAndMissingObjects"],
    "F03": ["DefaultIngestionSinkProcessorTest.partialBatchReplayUsesGlobalStableIdsAndNeverPublishesEarly"],
    "F04": ["EvidenceArchiveV9Test.damagedOrForeignRootNeverResolves","ProjectionCatalogV9Test.redis"],
    "F05": ["DefaultIngestionSinkProcessorTest.revokedEditPermissionStopsPublicationAfterIndexing",
            "PublishedEvidenceV9Test.redisAndObjects","EvidenceAdminV9Test.twoPersonBootstrap"],
    "F06": ["IngestionRecoveryTest.expiredWorkerCannotStartSinkAfterReplacementWorkerFinishes",
            "ManagedEvidenceWorkerV9Test.snapshotLeaseAndApproval"],
    "F07": ["ProjectionCatalogV9Test.memory","ProjectionCatalogV9Test.redis"],
    "F08": ["ProjectionCatalogV9Test.redis","PreparedIngestionRecoveryTest.lostCasResponseKeepsCommittedReferenceAndLaterWorkerLoadsIt"],
    "F09": ["GenerationRoutingV9Test.linkedRecallPinsBothHopsAndRechecksAnchor",
            "VerifiedCitationStreamV9Test.revocationBeforeEachFrameAndUnusedGroup",
            "SentenceChatV9Test.finalDenialNeverFallsBack","PublishedEvidenceV9Test.redisAndObjects"],
    "F10": ["GenerationGcV9Test.keepActiveAndRollbackTargetsAndRecoverAfterLostDelete",
            "KnowledgeVersionGarbageCollectorTest.purgesOnlyVersionsOutsideRollbackWindowAndNeverCrossesTenant",
            "KnowledgeVersionGarbageCollectorTest.oneSinkFailureIsReportedWithoutBlockingOtherSinkCleanup"],
    "F11": ["GenerationRoutingV9Test.stoppedRouteCannotReopenWithOldApproval",
            "GenerationRollbackV9Test.redis","GenerationRollbackV9Test.expiredProofCannotActivateOrBlockExplicitUnseal",
            "GenerationV9Test.stopCannotBeClearedBySwitch","ProjectionCatalogV9Test.redis"],
    "F12": ["LegacyBootstrapV9Test.partialPublicationCannotServeAndRequiresIndependentCurrentApproval",
            "LegacyInventoryV9Test.tombstonesMissingTasksAndInFlightWorkBlockEmptyBootstrap",
            "LegacyInventoryV9Test.corruptedSourceAndConcurrentRetirementNeverProduceCleanManifest",
            "ProjectionCatalogV9Test.redis","ObjectStorageIngestionPreparedStoreTest.workerWithVisibilityPolicyRejectsUnmarkedSnapshots"],
    "F13": ["IngestionAdmissionTest.coldTenantIsNotHiddenBehindHotBacklogAndTurnSurvivesNewStore",
            "IngestionRecoveryTest.retryBackoffIsDurableBoundedAndKeepsFailureStage"],
    "F14": ["GenerationRoutingV9Test.noAliasingWrongPartitionOrOldFence",
            "KnowledgeRoleRequestFilterTest.workerHasNoBusinessHttpSurfaceButKeepsProbes",
            "KnowledgeRoleRequestFilterTest.combinedCanDisableAllSynchronousUploadEntrypointsWithoutHidingReadsOrShare",
            "GenerationV9Test.rollbackFencesOldWorker"],
}


STORES = {
    "KnowledgeAuthzIntegrationTest.uploadWithoutHomeDepartmentIsDenied": (),
    "KnowledgeAuthzIntegrationTest.perUserVisibility_ownerSees_othersDont_untilGranted": (),
    "KnowledgeAuthzIntegrationTest.documentApiAuthz_getAndDelete_enforced": (),
    "KnowledgeAuthzIntegrationTest.listAndOverwrite_enforced": (),
    "ManagedStoresV9Test.submitIndexRetrieveAndRevoke": ("shadow",),
    "PhysicalDrillV9Test.realDeltasRollbackAndRecovery": ("physical", "hybrid", "recovery", "emergency"),
    "ColdRestoreDrillIT.restoreAfterSourceShutdown": ("cold",),
    "PhysicalGcV9Test.exactDeletionAndLostReplies": ("cleanup",),
    "GenerationGraphV9Test.mysqlEvidence": ("graph",),
    "ManagedWithdrawalV9Test.mysqlRedisRecovery": ("withdrawal",),
    "ManagedWithdrawalV9Test.mysqlRedisHeldQueue": ("held",),
    "ManagedWithdrawalV9Test.requestLockSelectsExactlyOneWinner": (),
}


def exported(target, name, marker):
    path = target / f"v9-{name}.json"
    if path.is_symlink() or not path.is_file() or path.stat().st_mtime_ns < marker.stat().st_mtime_ns:
        raise SystemExit(f"stale or missing export {path.name}")
    return path


def check(marker, stores_only=False):
    evidence = {}
    matrix = {scenario: list(rows) for scenario, rows in CASES.items()}
    for module in ("knowledge-service", "conversation-service"):
        for path in Path(module, "target/surefire-reports").glob("TEST-*.xml"):
            if path.stat().st_mtime_ns < marker.stat().st_mtime_ns:
                continue
            for test in ET.parse(path).iter("testcase"):
                key = test.attrib["classname"].split(".")[-1] + "." + test.attrib["name"]
                evidence.setdefault(key, []).append(
                    not any(test.find(tag) is not None for tag in ("skipped", "error", "failure")))
    target = Path("knowledge-service/target")
    if os.getenv("V9_QDRANT_PORT") or stores_only:
        for case, names in STORES.items():
            if evidence.get(case) != [True]:
                raise SystemExit(f"missing physical evidence {case}")
            for name in names:
                exported(target, name, marker)
        if stores_only:
            print("PASS 真实存储专项用例无跳过，导出均来自本轮")
            return
        for scenario in ("F04", "F05", "F11", "F12"):
            matrix[scenario].append("ColdRestoreDrillIT.restoreAfterSourceShutdown")
        matrix["F03"].append("ManagedStoresV9Test.submitIndexRetrieveAndRevoke")
        for scenario in ("F05", "F06", "F07", "F08", "F09", "F11", "F12", "F14"):
            matrix[scenario].append("PhysicalDrillV9Test.realDeltasRollbackAndRecovery")
        for scenario in ("F04", "F05", "F09", "F14"):
            matrix[scenario].append("GenerationGraphV9Test.mysqlEvidence")
        matrix["F14"].extend(["IngestionAdmissionTest.databaseCollationMustNotAliasManagedIdentifiers",
                               "ManagedWithdrawalV9Test.missingFenceBlocksManagedWiringBeforeAnyReservation"])
        matrix["F13"].extend(["IngestionWorkerLoopTest.rebuildBackoffCapsDelayResetsAndHandlesNanoTimeOverflow",
                               "IngestionWorkerLoopTest.repeatedDependencyFailuresBackOffWithoutStarvingOnlineJobs",
                               "IngestionWorkerLoopTest.saturatedRebuildCannotQueueOrBlockOnlineWorker"])
        matrix["F07"].extend(["ProjectionWindowV9Test.redisBoundedScan",
                               "ProjectionWindowV9Test.overlappingBatchesAndDifferentRunsCannotSkipAKey",
                               "ProjectionWindowV9Test.cancelledAndInterruptedScansPublishNothing",
                               "ProjectionResumeV9Test.scanOnceAcrossPagesAndCatchNewTailByDelta",
                               "ProjectionResumeV9Test.postBaselineChangesNeedTheirOwnDeltasEvenBeforeFirstScan"])
        matrix["F10"].append("PhysicalGcV9Test.exactDeletionAndLostReplies")
        matrix["F10"].append("GenerationGcV9Test.revocationBetweenScanAndDeleteLeavesEveryItemIntact")
        matrix["F06"].append("EmergencyRebuildV9Test.revocationAfterExternalWritePreventsPublication")
        matrix["F11"].extend(["ManagedWithdrawalV9Test.mysqlRedisHeldQueue",
                               "ManagedWithdrawalV9Test.alreadyClaimedOrUnknownCannotBeCountedAsHeld",
                               "ManagedWithdrawalV9Test.changedQueueAfterReviewCannotResume",
                               "EmergencyRebuildV9Test.revokedSealCannotBeActivated",
                               "EmergencyRebuildV9Test.emergencyForwardRemainsStoppedUntilFreshReview"])
        matrix["F01"].extend(["ManagedRetirementV9Test.concurrentVersionBlocksRetirementAndDuplicateReservation",
                               "ManagedWithdrawalV9Test.mysqlRedisRecovery",
                               "ManagedWithdrawalV9Test.requestLockSelectsExactlyOneWinner",
                               "ManagedWithdrawalV9Test.acceptedJobWinsEvenIfSqlResponseWasLost"])
        matrix["F08"].append("ManagedWithdrawalV9Test.replayAfterLostDirectoryResponseDecrementsOnlyItsOwnCounters")
        matrix["F05"].append("ManagedRetirementV9Test.failedRevocationBlocksSealingAndCannotBeStolen")
        matrix["F08"].append("ManagedRetirementV9Test.lostCatalogReplyIsRecoveredWithoutSecondEvent")
        # v6 固定受理竞争、原部门重放校验和真实 IAM 的回归证据，不能由旧索引冒充。
        matrix["F01"].extend([
            "JdbcIngestionContentDedupTest.competingDepartmentsCannotReuseTheSameAdmissionReceipt",
        ])
        matrix["F05"].extend([
            "KnowledgeIdentityV9Test.manualRetryChecksCurrentDepartmentBeforeReturningTheJobToTheWorker",
            "KnowledgeIdentityV9Test.replayCannotCarryTheOriginalGrantAcrossADepartmentChange",
            "KnowledgeIdentityV9Test.malformedSubjectsDoNotReachIamOrUseShadowErrorFallback",
            "KnowledgeIdentityV9Test.synchronousUploadRejectsAnAmbiguousDepartmentBeforeSplittingOrStorage",
            "KnowledgeResourceIdsTest.invalidIdentityNeverReachesRemoteGrantsOrShadowFallback",
            "CheckAccessShareTest.shareAndRevocationCannotApplyAnApprovalToAnotherDocument",
            "KnowledgeAuthzIntegrationTest.uploadWithoutHomeDepartmentIsDenied",
            "KnowledgeAuthzIntegrationTest.perUserVisibility_ownerSees_othersDont_untilGranted",
            "KnowledgeAuthzIntegrationTest.documentApiAuthz_getAndDelete_enforced",
            "KnowledgeAuthzIntegrationTest.listAndOverwrite_enforced",
        ])
        matrix["F06"].extend([
            "JdbcIngestionContentDedupTest.competingDepartmentsCannotReuseTheSameAdmissionReceipt",
            "KnowledgeIdentityV9Test.departmentIsNeverTrimmedIntoAnotherOwnerOnSubmissionOrReload",
        ])
        matrix["F14"].extend([
            "KnowledgeIdentityV9Test.singleUtf16UnitsMatchTheOfflineIdentityPolicy",
            "KnowledgeIdentityV9Test.nonBreakingAndControlCharactersAreRejectedWithoutChangingLegalIds",
            "KnowledgeIdentityV9Test.syncSourceAndOperatorAreCheckedBeforeStartingTheCollector",
            "KnowledgeResourceIdsTest.prefixMustBeUnambiguousWithoutRenamingExistingDocuments",
            "KnowledgeResourceIdsTest.ambiguousUploadStopsBeforeStorageOrReservation",
        ])
    for scenario, cases in matrix.items():
        for case in cases:
            if evidence.get(case) != [True]:
                raise SystemExit(f"{scenario} missing or unsuccessful {case}")
    report = {"scope": "isolated-component-drill", "production": "HOLD", "cases": matrix}
    if os.getenv("V9_QDRANT_PORT"):
        # 只为本次真实存储演练签出文件清单，防止上轮残留或单独重跑覆盖。
        report["schema"] = "isolated-component-drill/6"
        exports = {}
        for name in ("synthetic-selection", "table-results", "pdf-selection", "grid-selection",
                     "spans-selection", "template-pin", "stream", "roundtrip", "inventory",
                     "bootstrap", "rebuild", "shadow", "rollback", "physical", "hybrid",
                     "recovery", "graph", "cleanup", "emergency", "withdrawal", "paging", "held", "cold", "identity"):
            path = exported(target, name, marker)
            exports[path.name] = hashlib.sha256(path.read_bytes()).hexdigest()
        report["exports"] = exports
    (target / "v9-migration.json").write_text(json.dumps(report, indent=2) + "\n")
    print("PASS F01–F14 组件故障证据可追溯，生产切换保持 HOLD")


if __name__ == "__main__":
    check(Path(sys.argv[1]), sys.argv[2:] == ["--stores-only"])
