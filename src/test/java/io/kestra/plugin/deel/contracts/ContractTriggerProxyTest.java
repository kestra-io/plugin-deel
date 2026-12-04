package io.kestra.plugin.deel.contracts;

import io.kestra.core.models.property.Property;
import io.kestra.core.runners.RunContextFactory;
import io.kestra.core.utils.IdUtils;
import io.kestra.plugin.deel.AbstractDeelTriggerTest;
import io.kestra.plugin.deel.Basic407ProxyServer;
import org.junit.jupiter.api.Test;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ContractTriggerProxyTest extends AbstractDeelTriggerTest {

    private static final String BASE_URL = "http://deel.example.test/rest";

    private static final String CONTRACTS = """
        {"data": [{"id": "c1", "title": "Contract c1", "contract_type": "open", "status": "in_progress",
                   "created_at": "2024-06-01T00:00:00Z", "updated_at": "2024-06-01T00:00:00Z"}],
         "page": {"total_rows": 1}}
        """;

    private ContractTrigger trigger(String id, Basic407ProxyServer proxy, String password) {
        return ContractTrigger.builder()
            .id(id)
            .type("io.kestra.plugin.deel.contracts.ContractTrigger")
            .apiToken(Property.ofValue("test-token"))
            .baseUrl(Property.ofValue(BASE_URL))
            .proxy(proxy.configuration(password))
            .build();
    }

    @Test
    void pollsThroughAuthenticatedProxy() throws Exception {
        try (var proxy = new Basic407ProxyServer(uri -> Basic407ProxyServer.Response.json(CONTRACTS))) {
            var flowId = IdUtils.create();
            var triggerId = IdUtils.create();
            var trigger = trigger(triggerId, proxy, Basic407ProxyServer.PASSWORD);
            var runContext = runContext(applicationContext.getBean(RunContextFactory.class), trigger);

            var execution = trigger.evaluate(conditionContext(runContext), triggerContext(flowId, triggerId));

            assertThat(execution.isPresent(), is(false));
            assertThat(proxy.authorized(), hasSize(1));
            assertThat(proxy.authorized().getFirst().requestUri(), startsWith(BASE_URL + "/"));
            assertThat(proxy.authorized().getFirst().headers().get("authorization"), is("Bearer test-token"));
        }
    }

    @Test
    void wrongProxyPasswordFailsWithProxyMessage() throws Exception {
        try (var proxy = new Basic407ProxyServer(uri -> Basic407ProxyServer.Response.json(CONTRACTS))) {
            var flowId = IdUtils.create();
            var triggerId = IdUtils.create();
            var trigger = trigger(triggerId, proxy, "wrong");
            var runContext = runContext(applicationContext.getBean(RunContextFactory.class), trigger);
            var context = triggerContext(flowId, triggerId);

            var e = assertThrows(Exception.class, () -> trigger.evaluate(conditionContext(runContext), context));

            assertThat(e.getMessage(), containsString("Proxy authentication failed (407)"));
        }
    }
}
