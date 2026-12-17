package com.norule.musicbot.domain.honeypot;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.List;
import java.util.regex.Pattern;

public final class IpNetwork {
    private static final Pattern IPV4 = Pattern.compile("(?:0|[1-9][0-9]{0,2})(?:\\.(?:0|[1-9][0-9]{0,2})){3}");
    private static final Pattern IPV6 = Pattern.compile("[0-9A-Fa-f:.]+");
    private static final List<IpNetwork> NON_PUBLIC = List.of(
            "0.0.0.0/8", "10.0.0.0/8", "100.64.0.0/10", "127.0.0.0/8", "169.254.0.0/16",
            "172.16.0.0/12", "192.0.0.0/24", "192.0.2.0/24", "192.168.0.0/16", "198.18.0.0/15",
            "198.51.100.0/24", "203.0.113.0/24", "224.0.0.0/3",
            "2001::/23", "2001:db8::/32", "2002::/16", "2a06:98c0:3600::103/128", "3fff::/20")
            .stream().map(IpNetwork::parse).toList();
    private static final IpNetwork GLOBAL_V6 = parse("2000::/3");

    private final InetAddress address;
    private final int bits;

    private IpNetwork(InetAddress address, int bits) {
        this.address = address;
        this.bits = bits;
    }

    public static InetAddress literal(String value) {
        if (value == null || value.length() > 45) {
            throw new IllegalArgumentException("INVALID_IP");
        }
        try {
            if (value.contains(":") && IPV6.matcher(value).matches()) {
                // The colon forces the JDK's IPv6 literal parser and prevents host lookup.
                return InetAddress.getByName(value);
            }
            if (!IPV4.matcher(value).matches()) throw new IllegalArgumentException("INVALID_IP");
            String[] octets = value.split("\\.");
            byte[] bytes = new byte[4];
            for (int i = 0; i < bytes.length; i++) {
                int octet = Integer.parseInt(octets[i]);
                if (octet > 255) throw new IllegalArgumentException("INVALID_IP");
                bytes[i] = (byte) octet;
            }
            return InetAddress.getByAddress(bytes);
        } catch (UnknownHostException invalid) {
            throw new IllegalArgumentException("INVALID_IP");
        }
    }

    public static IpNetwork parse(String value) {
        String[] parts = value.trim().split("/", -1);
        InetAddress address = literal(parts[0]);
        int size = address.getAddress().length * 8;
        if (parts.length > 2 || (parts.length == 2 && !parts[1].matches("[0-9]{1,3}"))) {
            throw new IllegalArgumentException("INVALID_CIDR");
        }
        int bits = parts.length == 1 ? size : Integer.parseInt(parts[1]);
        if (parts[0].contains(":") && size == 32 && parts.length == 2) {
            if (bits < 96 || bits > 128) throw new IllegalArgumentException("INVALID_CIDR");
            bits -= 96;
        }
        if (bits > size) {
            throw new IllegalArgumentException("INVALID_CIDR");
        }
        byte[] network = address.getAddress();
        for (int i = bits; i < size; i++) {
            network[i / 8] &= (byte) ~(0x80 >>> (i % 8));
        }
        try {
            return new IpNetwork(InetAddress.getByAddress(network), bits);
        } catch (UnknownHostException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    public boolean contains(InetAddress candidate) {
        byte[] network = address.getAddress();
        byte[] actual = candidate.getAddress();
        if (network.length != actual.length) {
            return false;
        }
        for (int i = 0; i < bits; i++) {
            int mask = 0x80 >>> (i % 8);
            if (((network[i / 8] ^ actual[i / 8]) & mask) != 0) {
                return false;
            }
        }
        return true;
    }

    public boolean trustableProxyRange() {
        // A catch-all or a broad public network cannot identify the local reverse proxy.
        return bits >= (address.getAddress().length == 4 ? 24 : 120);
    }

    public static boolean publicAddress(InetAddress address) {
        return (address.getAddress().length == 4 || GLOBAL_V6.contains(address))
                && NON_PUBLIC.stream().noneMatch(network -> network.contains(address));
    }

    public String canonical() {
        return address.getHostAddress() + "/" + bits;
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof IpNetwork network && bits == network.bits && address.equals(network.address);
    }

    @Override
    public int hashCode() {
        return 31 * address.hashCode() + bits;
    }
}
