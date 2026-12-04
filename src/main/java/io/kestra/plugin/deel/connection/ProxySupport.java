package io.kestra.plugin.deel.connection;

import io.kestra.core.exceptions.IllegalVariableEvaluationException;
import io.kestra.core.http.client.configurations.ProxyConfiguration;
import io.kestra.core.runners.RunContext;

public final class ProxySupport {

    public static final String PROXY_AUTH_FAILED_MESSAGE =
        "Proxy authentication failed (407): check proxy.username and proxy.password";

    public static final String PROXY_DESCRIPTION = """
        Proxy used for every HTTP call of this task, including the Deel API and, for downloads, the pre-signed document host. \
        Set `type` to `HTTP` (or `SOCKS`) together with `address` and `port`: the default type `DIRECT` ignores the address. \
        `username` and `password` must be set together. When not set, no proxy is configured by the plugin.""";

    private ProxySupport() {
    }

    /**
     * The core client silently sends no credentials when only one of the two is set, so fail fast instead.
     */
    public static void validate(RunContext runContext, ProxyConfiguration proxy) throws IllegalVariableEvaluationException {
        if (proxy == null) {
            return;
        }
        var hasUsername = runContext.render(proxy.getUsername()).as(String.class).filter(v -> !v.isBlank()).isPresent();
        var hasPassword = runContext.render(proxy.getPassword()).as(String.class).filter(v -> !v.isBlank()).isPresent();
        if (hasUsername != hasPassword) {
            throw new IllegalArgumentException("proxy.username and proxy.password must be set together");
        }
    }
}
