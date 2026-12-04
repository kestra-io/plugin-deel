package io.kestra.plugin.deel.people;

import io.kestra.core.http.client.configurations.ProxyConfiguration;
import io.kestra.core.models.property.Property;
import io.kestra.core.models.tasks.common.FetchType;
import io.kestra.core.runners.RunContextFactory;
import io.kestra.plugin.deel.AbstractDeelTest;
import io.kestra.plugin.deel.Basic407ProxyServer;
import org.junit.jupiter.api.Test;

import java.net.Proxy;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;
import static org.junit.jupiter.api.Assertions.assertThrows;

class PeopleListProxyTest extends AbstractDeelTest {

    private static final String UNRESOLVABLE_BASE_URL = "http://deel.example.test/rest";

    private static final String PEOPLE = """
        {"data": [{"id": "1", "first_name": "John", "last_name": "Doe"}],
         "page": {"offset": 0, "total_rows": 1, "items_per_page": 25}}
        """;

    private PeopleList task(ProxyConfiguration proxy) {
        return PeopleList.builder()
            .apiToken(Property.ofValue("test-token"))
            .baseUrl(Property.ofValue(UNRESOLVABLE_BASE_URL))
            .fetchType(Property.ofValue(FetchType.FETCH))
            .proxy(proxy)
            .build();
    }

    @Test
    void routesThroughAuthenticatedProxy() throws Exception {
        try (var proxy = new Basic407ProxyServer(uri -> Basic407ProxyServer.Response.json(PEOPLE))) {
            var runContext = applicationContext.getBean(RunContextFactory.class).of();

            var output = task(proxy.configuration()).run(runContext);

            assertThat(output.getRows(), hasSize(1));
            assertThat(proxy.authorized(), hasSize(1));
            var seen = proxy.authorized().getFirst();
            assertThat(seen.requestUri(), startsWith(UNRESOLVABLE_BASE_URL + "/"));
            assertThat(seen.headers().get("authorization"), is("Bearer test-token"));
            assertThat(seen.headers().get("x-version"), is("2026-01-01"));
        }
    }

    @Test
    void wrongProxyPasswordFailsWithProxyMessage() throws Exception {
        try (var proxy = new Basic407ProxyServer(uri -> Basic407ProxyServer.Response.json(PEOPLE))) {
            var runContext = applicationContext.getBean(RunContextFactory.class).of();

            var e = assertThrows(Exception.class, () -> task(proxy.configuration("wrong")).run(runContext));

            assertThat(e.getMessage(), containsString("Proxy authentication failed (407)"));
            assertThat(proxy.authorized(), empty());
        }
    }

    @Test
    void usernameWithoutPasswordFailsFast() {
        var proxy = ProxyConfiguration.builder()
            .type(Property.ofValue(Proxy.Type.HTTP))
            .address(Property.ofValue("127.0.0.1"))
            .port(Property.ofValue(3128))
            .username(Property.ofValue("only-user"))
            .build();
        var runContext = applicationContext.getBean(RunContextFactory.class).of();

        var e = assertThrows(IllegalArgumentException.class, () -> task(proxy).run(runContext));

        assertThat(e.getMessage(), containsString("proxy.username and proxy.password must be set together"));
    }

    @Test
    void addressWithDefaultDirectTypeFailsFast() {
        var proxy = ProxyConfiguration.builder()
            .address(Property.ofValue("127.0.0.1"))
            .port(Property.ofValue(3128))
            .build();
        var runContext = applicationContext.getBean(RunContextFactory.class).of();

        var e = assertThrows(IllegalArgumentException.class, () -> task(proxy).run(runContext));

        assertThat(e.getMessage(), containsString("proxy.type must be HTTP when"));
    }

    @Test
    void socksTypeFailsFast() {
        var proxy = ProxyConfiguration.builder()
            .type(Property.ofValue(Proxy.Type.SOCKS))
            .address(Property.ofValue("127.0.0.1"))
            .port(Property.ofValue(1080))
            .build();
        var runContext = applicationContext.getBean(RunContextFactory.class).of();

        var e = assertThrows(IllegalArgumentException.class, () -> task(proxy).run(runContext));

        assertThat(e.getMessage(), containsString("SOCKS is not supported"));
    }
}
