package io.kestra.plugin.deel.connection;

import io.kestra.core.exceptions.IllegalVariableEvaluationException;
import io.kestra.core.http.client.configurations.ProxyConfiguration;
import io.kestra.core.runners.RunContext;

import java.net.Proxy;

public final class ProxySupport {

    public static final String PROXY_AUTH_FAILED_MESSAGE =
        "Proxy authentication failed (407): check proxy.username and proxy.password";

    public static final String PROXY_DESCRIPTION = """
        Proxy used for every HTTP call of this task, including the Deel API and, for downloads, the pre-signed document host. \
        Whenever `address` is set, `type` must be set to `HTTP` and `port` must be set too: the default type `DIRECT` is not compatible with an address and makes the task fail, and `SOCKS` is not supported by the Kestra HTTP client. \
        `username` and `password` must be set together. When not set, no proxy is configured by the plugin.""";

    private ProxySupport() {
    }

    /**
     * Fails fast on a DIRECT or SOCKS type with an address (the JDK rejects it obscurely) and on half-set credentials (the core client silently sends none).
     */
    public static void validate(RunContext runContext, ProxyConfiguration proxy) throws IllegalVariableEvaluationException {
        if (proxy == null) {
            return;
        }
        var hasAddress = runContext.render(proxy.getAddress()).as(String.class).filter(v -> !v.isBlank()).isPresent();
        if (hasAddress) {
            var rType = runContext.render(proxy.getType()).as(Proxy.Type.class).orElse(Proxy.Type.DIRECT);
            if (rType == Proxy.Type.DIRECT) {
                throw new IllegalArgumentException("proxy.type must be HTTP when proxy.address is set (the default DIRECT is not compatible with an address)");
            }
            if (rType == Proxy.Type.SOCKS) {
                throw new IllegalArgumentException("proxy.type SOCKS is not supported by the Kestra HTTP client: use HTTP");
            }
        }
        var hasUsername = runContext.render(proxy.getUsername()).as(String.class).filter(v -> !v.isBlank()).isPresent();
        var hasPassword = runContext.render(proxy.getPassword()).as(String.class).filter(v -> !v.isBlank()).isPresent();
        if (hasUsername != hasPassword) {
            throw new IllegalArgumentException("proxy.username and proxy.password must be set together");
        }
    }
}
