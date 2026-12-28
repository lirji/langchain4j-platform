package com.lrj.platform.knowledge.generation;

import java.util.*;
import static com.lrj.platform.knowledge.generation.GenerationBuildService.*;

/** 从任意顺序、可重复的目录遍历中保留游标之后最小的一段。重启只需按已确认的文档标识重扫。 */
final class ProjectionWindow {
    static final int CAPACITY=8192;
    private static final tools.jackson.databind.ObjectMapper JSON=new tools.jackson.databind.ObjectMapper();
    private final Job start;
    private final NavigableSet<String> ids=new TreeSet<>();
    private boolean truncated;

    private ProjectionWindow(Job start) { this.start=start; }

    /** Redis 的游标在恢复后可能失效，不能当作持久进度。扫描期间到达的新文档由连续增量兜底。 */
    static ProjectionWindow scan(CatalogStore store,Job start,Runnable checkpoint) {
        require(start.phase()==Phase.SCAN);
        checkpoint.run();
        var window=new ProjectionWindow(start);
        var deferred=new ArrayList<ProjectionCatalog.Document>(128);
        long[] progress={0,start.base()};
        store.visitDocuments((id,raw)->{
            if (++progress[0]%256==0) checkpoint.run();
            if (id.compareTo(start.cursor())<=0) return;
            var doc=JSON.readValue(raw,ProjectionCatalog.Document.class);
            require(id.equals(doc.id()));
            // 新增与覆盖交给增量追平。持续写入不能把扫描尾部无限推远，缺日志又不能当作已完成。
            if (doc.sequence()>start.base()) {
                progress[1]=Math.max(progress[1],doc.sequence());
                deferred.add(doc);
                if (deferred.size()==128) verifyDeltas(store,deferred);
                return;
            }
            window.ids.add(id);
            if (window.ids.size()>CAPACITY) {
                window.ids.pollLast();
                window.truncated=true;
            }
        });
        if (!deferred.isEmpty()) verifyDeltas(store,deferred);
        if (progress[1]>start.base())
            require(JSON.readValue(store.read("route"),GenerationRoute.class).sequence()>=progress[1]);
        // 半次扫描或租约已过期时不交付窗口，不推进目录的业务游标。
        checkpoint.run();
        return window;
    }

    private static void verifyDeltas(CatalogStore store,List<ProjectionCatalog.Document> pending) {
        var records=store.readAll(pending.stream().map(doc->"delta:"+doc.sequence()).toList());
        require(records.size()==pending.size());
        for (int i=0;i<records.size();i++) {
            if (!JSON.writeValueAsString(pending.get(i)).equals(records.get(i)))
                throw new IllegalStateException("INDEX_DELTA_GAP");
        }
        pending.clear();
    }

    /** 同一构建的多个租约可复用窗口。别的副本已越过窗口时，以最新持久进度重新扫描。 */
    boolean contains(Job job) {
        return job.phase()==Phase.SCAN && job.source().equals(start.source()) && job.target().equals(start.target())
                && job.epoch()==start.epoch() && job.readFence()==start.readFence() && job.base()==start.base()
                && job.run().equals(start.run()) && job.profile().equals(start.profile())
                && job.sourceProfile().equals(start.sourceProfile()) && job.cursor().compareTo(start.cursor())>=0
                && (!truncated || job.cursor().compareTo(ids.last())<0);
    }

    List<String> page(Job job,int size) {
        require(contains(job) && size>0 && size<=64);
        var page=new ArrayList<String>(size);
        var pending=ids.tailSet(job.cursor(),false).iterator();
        while (pending.hasNext() && page.size()<size) page.add(pending.next());
        return List.copyOf(page);
    }

    boolean complete(String cursor) {
        return !truncated && (ids.isEmpty() || cursor.compareTo(ids.last())>=0);
    }
}
