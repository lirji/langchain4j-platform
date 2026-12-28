package com.lrj.platform.knowledge.generation;

import com.lrj.platform.knowledge.DocumentSplitterFactory;
import com.lrj.platform.knowledge.authz.*;
import com.lrj.platform.knowledge.evidence.EvidenceArchive;
import com.lrj.platform.knowledge.ingest.job.*;
import com.lrj.platform.knowledge.lifecycle.*;
import dev.langchain4j.data.document.Metadata;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.*;
import static com.lrj.platform.knowledge.generation.GenerationBuildService.require;
import static com.lrj.platform.knowledge.generation.ProjectionCatalog.*;

/** 从已授权的已发布原件重新解析、切片、嵌入。只写受控候选目标，不执行正式入库的授权或登记。 */
record SourceProjector(IngestionJobStore jobs, DocumentSourceStore sources, DocumentRegistry documents,
                       KnowledgeAuthz authz, TableTemplateRegistry templates, String source,
                       GenerationSpec.Artifacts artifacts, DocumentSplitterFactory splitter,
                       DocumentParsingProperties limits, IngestionResourceProperties resources,
                       EmbeddingModel model, GenerationStores stores, EvidenceArchive.Writer writer)
        implements ProjectionWorker.Projector {

    @Override public Map<String,String> conditions() {
        return templates.resolve(source,artifacts.templates()).conditions();
    }

    /** 从权威任务固定版本与来源；不复用旧模型向量或旧代证据根。 */
    @Override public Projection prepare(Document doc, GenerationRoute.WriteTarget target, Runnable checkpoint) {
        String tenant = target.partition();
        var spec = GenerationSpec.from(splitter,limits,artifacts);
        require(target.profile().equals(spec.fingerprint()) && !doc.deleted());
        var job = jobs.findByDocumentVersion(tenant,doc.id(),doc.version()).orElseThrow();
        require(job.status()==IngestionStatus.READY && job.tenantId().equals(tenant)
                && doc.revision().equals(TemplateIngestion.revisionOf(job)));
        var info = documents.get(tenant,doc.id()).orElseThrow();
        require(!info.deleted() && info.version()==doc.version() && info.displayName().equals(job.displayName())
                && Objects.equals(info.category(),job.category()) && info.sizeBytes()==job.source().size());
        var view = new GenerationRoute.ReadView(tenant,target.generation(),target.epoch(),0,target.profile(),spec.space().id());
        var sink = target.purpose()==GenerationRoute.Purpose.BOOTSTRAP
                ? stores.initialTarget(view,spec.space().dimension()) : stores.buildTarget(view,spec.space().dimension());
        Runnable guard = () -> {
            checkpoint.run();
            require(authz.mode()==AuthzMode.ENFORCE && authz.checkDocument(tenant,job.userId(),doc.id(),"edit")
                    && documents.get(tenant,doc.id()).filter(info::equals).isPresent()
                    && jobs.find(tenant,job.jobId()).filter(job::equals).isPresent());
            conditions();
        };
        var work = new IngestionModelWork(resources,guard);
        guard.run();
        try (var parser = new ChunkingPreview(limits);
             var input = new DigestInputStream(sources.open(tenant,job.source()),MessageDigest.getInstance("SHA-256"))) {
            var parsed = parser.inspect(input,job.displayName());
            require(input.read()==-1 && job.source().contentHash().equals("sha256:"+HexFormat.of().formatHex(input.getMessageDigest().digest())));
            guard.run();
            var policy = templates.resolve(source,artifacts.templates()).policy();
            var plan = splitter.planTables(parsed,policy,spec,work);
            var fields = new ArrayList<>(List.of("rebuild-artifact/1",tenant,target.generation(),target.profile(),doc.revision()));
            plan.chunks().forEach(c -> fields.add(c.text()));
            String artifact = GenerationSpec.hash(fields);
            var projection = new Projection(tenant,target.generation(),target.profile(),doc.id(),doc.version(),
                    doc.revision(),artifact,3,3);
            var archive = EvidenceArchive.write(projection.identity(),plan,writer,guard);
            var segments = new ArrayList<TextSegment>();
            for (var chunk : plan.chunks()) {
                var meta = new Metadata().put("tenantId",tenant).put("docId",doc.id())
                        .put("version",Long.toString(doc.version())).put("index",Integer.toString(segments.size()))
                        .put("displayName",job.displayName()).put("file_name",job.displayName()).put("v9_artifact",artifact);
                if (job.category()!=null) meta.put("category",job.category());
                segments.add(TextSegment.from(chunk.text(),meta));
            }
            work.validateMetadata(segments);
            var vectors = work.embed(model,segments,IngestionModelWork.Stage.FINAL_EMBEDDING);
            require(vectors.stream().allMatch(v -> v.dimension()==spec.space().dimension()));
            var prepared = new PreparedIngestionDocument(info,segments,vectors);
            for (var batch : new IngestionBatcher(resources).sinkBatches(prepared)) {
                guard.run();
                var ids = new ArrayList<String>();
                for (int i=batch.from(); i<batch.to(); i++)
                    ids.add(UUID.nameUUIDFromBytes((artifact+"/"+i).getBytes(StandardCharsets.UTF_8)).toString());
                var page = segments.subList(batch.from(),batch.to());
                sink.vectors().addAll(ids,vectors.subList(batch.from(),batch.to()),page);
                guard.run();
                sink.indexer().index(page);
                guard.run();
            }
            return projection.bind(archive);
        } catch (IOException | NoSuchAlgorithmException e) {
            throw new IllegalStateException("INDEX_BUILD_SOURCE",e);
        }
    }
}
