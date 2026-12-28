package com.lrj.platform.knowledge.generation;

import org.junit.jupiter.api.Test;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;
import static com.lrj.platform.knowledge.generation.GenerationRoute.Gate.*;

class GenerationV9Test {
    private static final String D = "b".repeat(64);
    private static GenerationSpec spec(String model) {
        return new GenerationSpec(Map.of("size","300","strategy","recursive"),D,D,D,
                new GenerationSpec.Space("test",model,D,D,"q","d",768,true,"cosine"));
    }
    private final GenerationSpec a = spec(D), b = spec("a".repeat(64));
    private final GenerationRoute route = new GenerationRoute("A","G0",7,0,103,OPEN,false,a);

    @Test void immutableProfile() {
        assertNotEquals(a.space().id(),b.space().id());
        assertNotEquals(a.fingerprint(),b.fingerprint());
        assertEquals(a.fingerprint(),new GenerationSpec(Map.of("strategy","recursive","size","300"),
                D,D,D,a.space()).fingerprint());
        assertThrows(IllegalArgumentException.class, () -> spec("latest"));
    }

    @Test void rollbackFencesOldWorker() {
        var old = route.admit("upload",1);
        var drain = route.transition(DRAINING);
        drain.verifyLive(old,1);
        assertThrows(IllegalStateException.class, () -> drain.admit("new",2));
        assertThrows(IllegalStateException.class, () -> drain.verifyLive(old,2));
        var frozen = drain.transition(FROZEN);
        assertThrows(IllegalStateException.class, () -> frozen.activate(route,103,"G1",b));
        assertThrows(IllegalStateException.class, () -> frozen.activate(frozen,102,"G1",b));
        var active = frozen.activate(frozen,103,"G1",b);
        var back = active.transition(DRAINING).transition(FROZEN);
        var restored = back.activate(back,103,"G0",a);
        assertEquals(9,restored.epoch());
        assertThrows(IllegalStateException.class, () -> restored.verifyLive(old,1));
        assertThrows(IllegalStateException.class, () -> route.transition(FROZEN));
    }

    @Test void stopCannotBeClearedBySwitch() {
        var stopped = route.transition(SUSPENDED);
        assertNotEquals(route.view(),stopped.resumeRead().view());
        var frozen = stopped.transition(DRAINING).transition(FROZEN);
        assertThrows(IllegalStateException.class, () -> frozen.transition(OPEN));
        var next = frozen.activate(frozen,103,"G1",b);
        assertThrows(IllegalStateException.class,next::view);
        assertEquals("G1",next.resumeRead().view().generation());
    }
}
