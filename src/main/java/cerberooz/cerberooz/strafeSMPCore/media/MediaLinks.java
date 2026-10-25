package cerberooz.cerberooz.strafeSMPCore.media;

import java.net.*;
import java.util.*;

final class MediaLinks {
    static URI validate(String link) throws URISyntaxException {
        URI u = new URI(link);
        String host = u.getHost();
        if (link.length() > 512
                || u.toASCIIString().length() > 512
                || !"https".equalsIgnoreCase(u.getScheme())
                || host == null
                || u.getUserInfo() != null
                || (u.getPort() != -1 && u.getPort() != 443)
                || host.equalsIgnoreCase("localhost")
                || !host.contains(".")
                || host.matches("[0-9.]+")
                || host.contains(":"))
            throw new URISyntaxException(link, "Invalid public HTTPS URL");
        return u;
    }

    static String canonical(String link) {
        URI u = URI.create(link);
        String host = u.getHost().toLowerCase(Locale.ROOT), path = u.getPath();
        if (Set.of("youtu.be", "www.youtu.be").contains(host) && path.matches("/[A-Za-z0-9_-]{11}"))
            return "youtube:" + path.substring(1);
        if (Set.of("youtube.com", "www.youtube.com", "m.youtube.com", "music.youtube.com")
                .contains(host)) {
            if (path.matches("/(shorts|live|embed)/[A-Za-z0-9_-]{11}/?"))
                return "youtube:" + path.split("/")[2];
            if (path.equals("/watch") && u.getRawQuery() != null)
                for (String part : u.getRawQuery().split("&"))
                    if (part.matches("v=[A-Za-z0-9_-]{11}")) return "youtube:" + part.substring(2);
        }
        if ((host.equals("tiktok.com") || host.endsWith(".tiktok.com"))
                && path.matches("/@[^/]+/video/[0-9]+/?"))
            return "tiktok:" + path.replaceAll(".*/video/", "").replace("/", "");
        return host + path + (u.getRawQuery() == null ? "" : "?" + u.getRawQuery());
    }
}
