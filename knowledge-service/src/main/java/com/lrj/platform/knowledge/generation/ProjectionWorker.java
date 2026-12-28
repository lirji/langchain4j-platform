package com.lrj.platform.knowledge.generation;

import java.util.*;
import static com.lrj.platform.knowledge.generation.GenerationBuildService.*;
import static com.lrj.platform.knowledge.generation.ProjectionCatalog.*;

/** 单次执行有界，进程恢复只认可目录中的游标，不使用内存任务计数作为完成证明。 */
final class ProjectionWorker {
    interface Projector {
        /** 在每个外部批次前调用校验。物理写入必须按版本隔离且可重复。 */
        default Map<String,String> conditions() { return Map.of(); }
        Projection prepare(Document document, GenerationRoute.WriteTarget target, Runnable checkpoint);
    }
    private final GenerationBuildService service;
    private final Projector projector;
    private final ChangeReplay changes;

    ProjectionWorker(GenerationBuildService service, Projector projector) {
        this.service = service;
        this.projector = projector;
        this.changes = new ChangeReplay(service.store());
    }

    /** 目录按文档标识排序；扫描期间落在游标前的新文档由基线之后的增量覆盖。 */
    Job page(String owner, long leaseMillis, int limit) {
        require(limit > 0 && limit <= 64);
        Job job = service.claim(owner,leaseMillis);
        if (job.phase() == Phase.SCAN) {
            String cursor = job.cursor();
            var ids = service.store().documents().stream().filter(id -> id.compareTo(cursor)>0)
                    .sorted().limit(limit+1).toList();
            for (String id : ids.subList(0,Math.min(limit,ids.size())))
                job = process(job,changes.current(id),null);
            if (ids.size() <= limit) job = service.scanned(job);
        } else {
            long high = service.route(job).sequence();
            for (int i=0; i<limit && job.applied()<high; i++) {
                var step = changes.next(job.applied());
                job = process(job,step.current(),step.event());
            }
        }
        return service.release(job);
    }

    private Job process(Job job, Document doc, Document event) {
        service.checkpoint(job);
        var route = service.route(job);
        var target = new GenerationRoute.WriteTarget(route.partition(),job.target(),Math.incrementExact(job.epoch()),
                job.profile(),job.run(),job.fence(),event == null ? GenerationRoute.Purpose.BUILD
                        : GenerationRoute.Purpose.CATCH_UP);
        Projection ready = null;
        if (!doc.deleted()) {
            ready = service.existing(job,doc);
            if (ready == null) ready = projector.prepare(doc,target,() -> {
                service.checkpoint(job);
                require(changes.current(doc.id()).equals(doc));
            });
        }
        return service.advance(job,doc,event,ready,projector.conditions());
    }
}
