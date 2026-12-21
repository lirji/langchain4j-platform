package com.lrj.platform.conversation.memory.profile;

import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import static org.assertj.core.api.Assertions.assertThat;

class WorkspaceTraceFilterTest {
    @Test void callerCannotChooseTrace() throws Exception {
        var filter = new WorkspaceTraceFilter();
        var req = new MockHttpServletRequest("POST","/chat");
        req.addHeader("X-Workspace-Trace","fake");
        var res = new MockHttpServletResponse();
        filter.doFilter(req,res,(in,out)->assertThat(MDC.get("workspaceTrace"))
                .isEqualTo(res.getHeader("X-Workspace-Trace")).isNotEqualTo("fake").hasSize(36));
        assertThat(MDC.get("workspaceTrace")).isNull();
    }
}
