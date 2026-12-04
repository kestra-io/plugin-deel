package io.kestra.plugin.deel.documents;

import org.apache.hc.client5.http.SystemDefaultDnsResolver;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Arrays;

/**
 * Resolver used for the actual connection, so a name that later resolves to another address (DNS rebinding)
 * and a literal IP host are both checked. One private address among the results is enough to refuse.
 */
final class PublicAddressDnsResolver extends SystemDefaultDnsResolver {

    static final String REFUSED_MESSAGE = "Refusing to download the document: its host resolves to a private or local address";

    static final class PrivateAddressException extends UnknownHostException {
        PrivateAddressException() {
            super(REFUSED_MESSAGE);
        }
    }

    @Override
    public InetAddress[] resolve(String host) throws UnknownHostException {
        var addresses = super.resolve(host);
        if (Arrays.stream(addresses).anyMatch(PublicAddressDnsResolver::isPrivateOrLocal)) {
            throw new PrivateAddressException();
        }
        return addresses;
    }

    static boolean isPrivateOrLocal(InetAddress address) {
        return address.isAnyLocalAddress()
            || address.isLoopbackAddress()
            || address.isLinkLocalAddress()
            || address.isSiteLocalAddress()
            || address.isMulticastAddress()
            || (address instanceof Inet6Address && (address.getAddress()[0] & 0xFE) == 0xFC);
    }
}
