package io.kestra.plugin.deel.documents;

import org.apache.hc.client5.http.SystemDefaultDnsResolver;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Arrays;
import java.util.stream.IntStream;

// Checked on the actual connection, so DNS rebinding and literal IPs are covered; one bad address refuses.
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
            || isCarrierGradeNat(address)
            || isUniqueLocalOrNat64(address);
    }

    private static boolean isCarrierGradeNat(InetAddress address) {
        var bytes = address.getAddress();
        return bytes.length == 4 && (bytes[0] & 0xFF) == 100 && (bytes[1] & 0xC0) == 64;
    }

    private static boolean isUniqueLocalOrNat64(InetAddress address) {
        if (!(address instanceof Inet6Address)) {
            return false;
        }
        var bytes = address.getAddress();
        var uniqueLocal = (bytes[0] & 0xFE) == 0xFC;
        var nat64 = bytes[0] == 0x00 && bytes[1] == 0x64 && (bytes[2] & 0xFF) == 0xFF && (bytes[3] & 0xFF) == 0x9B
            && IntStream.range(4, 12).allMatch(i -> bytes[i] == 0);
        return uniqueLocal || nat64;
    }
}
