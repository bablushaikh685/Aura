package com.antigravity.ide;

import java.io.IOException;
import java.net.InetAddress;
import java.net.URL;

/** Blocks agent-driven web fetches from reaching loopback, LAN and link-local hosts (SSRF). */
public final class NetGuard {
    private NetGuard() {}

    public static boolean isPublic(InetAddress a) {
        if (a.isAnyLocalAddress() || a.isLoopbackAddress() || a.isLinkLocalAddress()
                || a.isSiteLocalAddress() || a.isMulticastAddress()) return false;
        byte[] b = a.getAddress();
        // shortcut: 100.64/10 (CGNAT) and fc00::/7 (ULA) checked by hand; DNS rebinding between check and connect is not covered.
        if (b.length == 4 && (b[0] & 0xff) == 100 && (b[1] & 0xc0) == 64) return false;
        if (b.length == 16 && (b[0] & 0xfe) == 0xfc) return false;
        return true;
    }

    public static void assertPublicUrl(String url) throws IOException {
        URL u = new URL(url);
        String p = u.getProtocol();
        if (!"http".equals(p) && !"https".equals(p)) throw new IOException("Only http(s) URLs allowed");
        for (InetAddress a : InetAddress.getAllByName(u.getHost())) {
            if (!isPublic(a)) throw new IOException("Blocked: " + u.getHost() + " is a private or local address");
        }
    }

    /** Run: javac NetGuard.java && java -ea NetGuard */
    public static void main(String[] args) throws Exception {
        String[] bad = {"127.0.0.1", "10.1.2.3", "192.168.0.5", "172.16.9.9", "169.254.169.254", "100.64.0.1", "0.0.0.0", "::1", "fd00::1", "fe80::1"};
        String[] ok = {"8.8.8.8", "1.1.1.1", "142.250.80.46", "2606:4700:4700::1111"};
        for (String s : bad) assert !isPublic(InetAddress.getByName(s)) : s;
        for (String s : ok) assert isPublic(InetAddress.getByName(s)) : s;
        System.out.println("NetGuard self-check passed");
    }
}
