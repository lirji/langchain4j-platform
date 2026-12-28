package com.lrj.platform.knowledge.generation;

import com.lrj.platform.knowledge.evidence.EvidenceArchive;
import com.lrj.platform.knowledge.lifecycle.ParsedDocument;
import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class GenerationComparisonV9Test {
    private GenerationComparison.Manifest fixture(int page) {
        var location=new ParsedDocument.Location(page,null,null,null,1,1,1,null,null);
        var entry=new EvidenceArchive.Entry(0,0,2,location,1,1,"合计");
        var sample=new GenerationComparison.Sample(List.of(1f),"doc",List.of(entry));
        return new GenerationComparison.Manifest("tenant","actor","run","G0","G1",1,2,"left","right",
                Map.of("doc",new ProjectionCatalog.Document("doc",1,"revision",1,false)),List.of(sample));
    }

    @Test void approvalBindsGoldAndEmptySamplesCannotPass() {
        var plan=fixture(1);
        assertEquals(plan.digest(),fixture(1).digest());
        assertNotEquals(plan.digest(),fixture(2).digest());
        assertThrows(IllegalStateException.class,()->new GenerationComparison.Manifest(
                "tenant","actor","run","G0","G1",1,2,"left","right",plan.scope(),List.of()));
        assertThrows(IllegalStateException.class,()->new GenerationComparison.Sample(
                List.of(Float.NaN),"doc",plan.samples().getFirst().required()));
        assertThrows(IllegalStateException.class,()->new GenerationComparison.Sample(List.of(1f),"doc",List.of()));
    }

    @Test void hybridApprovalCoversQueryAndFusionAndRejectsPublicScope() {
        var manifest=fixture(1);
        var strategy=com.lrj.platform.knowledge.search.FusionStrategy.RRF;
        var plan=new GenerationComparison.HybridPlan(manifest,List.of("合计"),strategy,60,8);
        assertNotEquals(manifest.digest(),plan.digest());
        assertNotEquals(plan.digest(),new GenerationComparison.HybridPlan(manifest,List.of("数量"),strategy,60,8).digest());
        assertNotEquals(plan.digest(),new GenerationComparison.HybridPlan(manifest,List.of("合计"),strategy,61,8).digest());
        assertNotEquals(plan.digest(),new GenerationComparison.HybridPlan(manifest,List.of("合计"),strategy,60,9).digest());
        assertThrows(IllegalStateException.class,()->new GenerationComparison.HybridPlan(manifest,List.of(),strategy,60,3));
        assertThrows(IllegalStateException.class,()->new GenerationComparison.HybridPlan(manifest,List.of(" "),strategy,60,3));
        assertThrows(IllegalStateException.class,()->new GenerationComparison.HybridPlan(manifest,List.of("合计"),strategy,60,65));
        assertThrows(IllegalStateException.class,()->new GenerationComparison.Manifest("__public__","actor","run","G0","G1",
                1,2,"left","right",manifest.scope(),manifest.samples()));
    }

    @Test void reversePauseRetainsPendingWithoutForwardLabels() {
        var registry=new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        try {
            var metrics=new GenerationMetrics(registry,Clock.systemUTC(),true);
            metrics.paused(2);
            assertEquals(2d,registry.get("rag.generation.pending").tag("direction","reverse").gauge().value());
            assertNull(registry.find("rag.generation.lag").tag("direction","forward").gauge());
            metrics.clear();
            assertEquals(0d,registry.get("rag.generation.pending").gauge().value());
        } finally { registry.close(); }
    }

    @Test void actualPrometheusNamesAndStallResetWithoutSensitiveLabels() {
        var clock=mock(Clock.class);
        when(clock.millis()).thenReturn(1000L);
        var registry=new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        try {
            var m=new GenerationMetrics(registry,clock);
            var job=new GenerationBuildService.Job("secret-run","G0",1,0,"left","G1","right",4,"secret-doc",
                    4,GenerationBuildService.Phase.SCAN,"",1,0);
            m.sample(job,8,2);
            m.record(GenerationMetrics.Outcome.FAILED,1000);
            when(clock.millis()).thenReturn(351000L);
            m.sample(job,9,2);
            assertEquals(350d,registry.get("rag.generation.stalled.seconds").gauge().value());
            assertEquals(5d,registry.get("rag.generation.lag").gauge().value());
            String text=registry.scrape();
            assertTrue(text.contains("rag_generation_stalled_seconds "));
            assertTrue(text.contains("rag_generation_pending{"));
            assertTrue(text.contains("rag_projection_stage_seconds_count{"));
            assertFalse(text.contains("secret-"));
            m.sample(job.change("",2,0,"next",5,GenerationBuildService.Phase.REPLAY),9,1);
            assertEquals(0d,registry.get("rag.generation.stalled.seconds").gauge().value());
            m.clear();
            assertEquals(0d,registry.get("rag.generation.pending").gauge().value());
        } finally { registry.close(); }
    }
}
