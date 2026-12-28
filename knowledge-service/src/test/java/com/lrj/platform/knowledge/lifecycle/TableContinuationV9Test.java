package com.lrj.platform.knowledge.lifecycle;

import org.junit.jupiter.api.Test;
import java.util.List;
import static com.lrj.platform.knowledge.lifecycle.TableContinuation.*;
import static org.junit.jupiter.api.Assertions.*;

class TableContinuationV9Test {
    private Edge edge(int page,int n,double x,String unit,boolean marker) {
        return new Edge(page,"left","A","7",unit,"quote",List.of("序号","单价"),
                List.of(0d,x,1d),.1,true,false,marker,n);
    }

    @Test void ambiguousAndDriftingTablesDoNotJoin() {
        var a = edge(4,17,.5,"元",false);
        var b = edge(5,18,.515,"元",false);
        var c = edge(6,19,.53,"元",false);
        var link = resolve(a,List.of(a),List.of(b)).getFirst();
        assertEquals(80,link.score());
        assertEquals(Outcome.JOIN,link.outcome());
        assertFalse(joinsDescription(link,true,true,false,false,false,false));
        assertFalse(joinsDescription(link,true,true,true,true,false,true));
        assertTrue(joinsDescription(link,true,true,true,true,false,false));
        assertEquals(Outcome.SEPARATE,resolve(a,List.of(b),List.of(c)).getFirst().outcome());
        assertEquals(Outcome.SEPARATE,resolve(a,List.of(a),List.of(edge(5,18,.5,"万元",true))).getFirst().outcome());
        assertEquals(65,resolve(a,List.of(a),List.of(edge(5,20,.5,"元",false))).getFirst().score());
        var ties = resolve(a,List.of(a),List.of(edge(5,20,.5,"元",true),b));
        assertTrue(ties.stream().allMatch(x -> x.outcome() == Outcome.REVIEW));
    }
}
