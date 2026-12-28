package com.lrj.platform.knowledge.generation;

import tools.jackson.databind.ObjectMapper;
import static com.lrj.platform.knowledge.generation.ProjectionCatalog.Document;
import static com.lrj.platform.knowledge.generation.GenerationBuildService.require;

/** 只读取下一个连续事件。旧事件被覆盖时必须核实同文档后继，实际构建最新版本。 */
final class ChangeReplay {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final CatalogStore store;
    ChangeReplay(CatalogStore store) { this.store = store; }

    private Document read(String field) {
        String raw = store.read(field);
        if (raw == null) throw new IllegalStateException("INDEX_DELTA_GAP");
        return JSON.readValue(raw,Document.class);
    }

    Document current(String id) {
        var doc = read("doc:"+id);
        require(doc.id().equals(id));
        return doc;
    }

    record Step(Document event, Document current) {}
    Step next(long applied) {
        long seq = Math.incrementExact(applied);
        var event = read("delta:"+seq);
        require(event.sequence() == seq);
        var doc = current(event.id());
        if (!doc.equals(event)) {
            require(!event.deleted() && doc.sequence() > seq && (doc.version() > event.version()
                    || doc.deleted() && doc.version() == event.version() && doc.revision().equals(event.revision())));
            require(doc.equals(read("delta:"+doc.sequence())));
        }
        return new Step(event,doc);
    }
}
