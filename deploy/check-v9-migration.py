"""从本轮 Surefire 用例生成故障证据索引。任何缺失、跳过或重复的用例均阻止通过。"""
from pathlib import Path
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


def check(marker):
    evidence = {}
    for module in ("knowledge-service", "conversation-service"):
        for path in Path(module, "target/surefire-reports").glob("TEST-*.xml"):
            if path.stat().st_mtime_ns < marker.stat().st_mtime_ns:
                continue
            for test in ET.parse(path).iter("testcase"):
                key = test.attrib["classname"].split(".")[-1] + "." + test.attrib["name"]
                evidence.setdefault(key, []).append(
                    not any(test.find(tag) is not None for tag in ("skipped", "error", "failure")))
    if os.getenv("V9_QDRANT_PORT"):
        CASES["F03"].append("ManagedStoresV9Test.submitIndexRetrieveAndRevoke")
    for scenario, cases in CASES.items():
        for case in cases:
            if evidence.get(case) != [True]:
                raise SystemExit(f"{scenario} missing or unsuccessful {case}")
    Path("knowledge-service/target/v9-migration.json").write_text(json.dumps(
        {"scope": "isolated-component-drill", "production": "HOLD", "cases": CASES}, indent=2) + "\n")
    print("PASS F01–F14 组件故障证据可追溯，生产切换保持 HOLD")


if __name__ == "__main__":
    check(Path(sys.argv[1]))
