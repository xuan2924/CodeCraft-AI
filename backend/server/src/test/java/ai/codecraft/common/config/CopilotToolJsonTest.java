package ai.codecraft.common.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.core.exc.StreamConstraintsException;
import org.junit.jupiter.api.Test;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;

class CopilotToolJsonTest {
    @Test void toolLimitsDoNotWidenOrdinaryHttpJson() throws Exception {
        var config = new ApplicationConfiguration();
        var builder = new Jackson2ObjectMapperBuilder();
        config.boundedJson().customize(builder);
        var primary = config.applicationJson(builder);
        var tools = config.copilotToolJson(primary);
        var body = "{\"content\":\"" + "x".repeat(128 * 1024) + "\"}";
        assertThat(tools.readTree(body).path("content").textValue()).hasSize(128 * 1024);
        assertThatThrownBy(() -> primary.readTree(body)).isInstanceOf(StreamConstraintsException.class);
        assertThat(primary.getFactory().streamReadConstraints().getMaxDocumentLength()).isEqualTo(16384);
        assertThat(primary.getFactory().streamReadConstraints().getMaxStringLength()).isEqualTo(4096);
    }
}
