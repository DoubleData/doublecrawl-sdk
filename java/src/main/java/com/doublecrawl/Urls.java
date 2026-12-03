package com.doublecrawl;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The one URL check, for targets and base URLs alike. It reads only the scheme and the host, by
 * string rules, so non-ASCII hosts and any path, query or fragment pass as given. Spaces and
 * control characters are never allowed.
 */
final class Urls {
    private static final Pattern PORT = Pattern.compile("[0-9]{1,5}");
    private static final Pattern SCHEME_AND_AUTHORITY = Pattern.compile("^(?i:https?)://([^/?#]*)");

    private Urls() {}

    /**
     * @return whether {@code url} is an {@code http} or {@code https} URL with a non-empty host, a
     *     valid port when one is given, and no space or control character
     */
    static boolean isHttp(String url) {
        if (url == null || url.chars().anyMatch(c -> c <= ' ' || c == 0x7f)) {
            return false;
        }
        Matcher m = SCHEME_AND_AUTHORITY.matcher(url);
        if (!m.lookingAt()) {
            return false;
        }
        String authority = m.group(1);
        String hostAndPort = authority.substring(authority.lastIndexOf('@') + 1);
        int hostEnd;
        String host;
        if (hostAndPort.startsWith("[")) {
            hostEnd = hostAndPort.indexOf(']') + 1;
            if (hostEnd == 0) {
                return false;
            }
            host = hostAndPort.substring(1, hostEnd - 1);
        } else {
            int colon = hostAndPort.indexOf(':');
            hostEnd = colon < 0 ? hostAndPort.length() : colon;
            host = hostAndPort.substring(0, hostEnd);
        }
        String rest = hostAndPort.substring(hostEnd);
        boolean portOk = rest.isEmpty() || (rest.charAt(0) == ':' && isPort(rest.substring(1)));
        return !host.isEmpty() && portOk;
    }

    /** An empty port means the scheme's default; otherwise 1-5 digits in 1-65535. */
    private static boolean isPort(String port) {
        if (port.isEmpty()) {
            return true;
        }
        if (!PORT.matcher(port).matches()) {
            return false;
        }
        int number = Integer.parseInt(port);
        return number >= 1 && number <= 65535;
    }
}
