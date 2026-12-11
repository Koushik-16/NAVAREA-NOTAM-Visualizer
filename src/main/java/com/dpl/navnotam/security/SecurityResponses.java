package com.dpl.navnotam.security;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

/** Small JSON answers written by security filters, which run before Spring MVC can render anything. */
final class SecurityResponses {

    private SecurityResponses() {
    }

    static void json(HttpServletResponse response, int status, String error) throws IOException {
        json(response, status, error, null);
    }

    static void json(HttpServletResponse response, int status, String error, String flag) throws IOException {
        if (response.isCommitted()) {
            return;
        }
        response.setStatus(status);
        response.setContentType("application/json");
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setHeader("Cache-Control", "no-store");
        String body = "{\"error\":\"" + escape(error) + "\"" + (flag == null ? "" : ",\"" + flag + "\":true") + "}";
        response.getWriter().write(body);
    }

    /** Paths that answer in JSON. Everything else is a page, and goes to the sign-in page instead. */
    static boolean isApi(HttpServletRequest request) {
        String path = path(request);
        return path.startsWith("/api/") || path.startsWith("/gis/") || path.startsWith("/maps/");
    }

    static String path(HttpServletRequest request) {
        return request.getRequestURI().substring(request.getContextPath().length());
    }

    private static String escape(String text) {
        StringBuilder out = new StringBuilder(text.length());
        for (char c : text.toCharArray()) {
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                default -> {
                    if (c < 0x20) {
                        out.append(String.format("\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
                }
            }
        }
        return out.toString();
    }
}
