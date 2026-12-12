package com.lrj.platform.protocol;

import com.lrj.platform.protocol.asynctask.AsyncTask;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 滚动升级期间，两代 JSON 读取器必须对相同任务响应产生相同的租约代次。 */
class AsyncTaskJsonCompatibilityTest {

    @Test
    void acceptsLegacyResponsesAndRejectsNegativeEpochs() throws Exception {
        var legacy = new com.fasterxml.jackson.databind.ObjectMapper();
        var current = tools.jackson.databind.json.JsonMapper.builder().build();
        for (String json : new String[]{"{}", "{\"leaseEpoch\":null}", "{\"leaseEpoch\":42}"}) {
            long expected = json.contains("42") ? 42 : 0;
            assertThat(legacy.readValue(json, AsyncTask.class).leaseEpoch()).isEqualTo(expected);
            assertThat(current.readValue(json, AsyncTask.class).leaseEpoch()).isEqualTo(expected);
        }
        String invalid = "{\"leaseEpoch\":-1}";
        assertThatThrownBy(() -> legacy.readValue(invalid, AsyncTask.class))
                .hasRootCauseInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> current.readValue(invalid, AsyncTask.class))
                .hasRootCauseInstanceOf(IllegalArgumentException.class);
    }
}
