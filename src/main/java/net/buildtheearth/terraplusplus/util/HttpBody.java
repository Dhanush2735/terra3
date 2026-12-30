package net.buildtheearth.terraplusplus.util;

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.StringReader;
import java.net.HttpURLConnection;
import java.nio.charset.StandardCharsets;
import java.util.zip.GZIPInputStream;
import java.util.zip.InflaterInputStream;

/**
 * Safe reader for HTTP response bodies coming from Overpass (OSM / OHM),
 * VIDA and the Microsoft building index.
 *
 * <p>Why this exists — 2026-12-27 live log:
 * <pre>
 * [Terra++OHM-Struct/WARN]: OHM parse failed:
 *   com.google.gson.stream.MalformedJsonException: Use JsonReader.setLenient(true)
 *   to accept malformed JSON at line 1 column 8 path $
 * </pre>
 * The old per-class {@code readResponse} only decompressed when the
 * {@code Content-Encoding: gzip} header was present. Overpass mirrors,
 * corporate proxies and Cloudflare edges routinely hand back
 * <em>gzip bytes with no (or a rewritten) header</em>, so the JSON text
 * started with the 0x1f 0x8b magic and Gson failed a few characters in.
 * Three rules here:
 *
 * <ol>
 *   <li><b>Sniff the bytes, do not trust the header.</b> gzip / zlib magic
 *       wins over {@code Content-Encoding}; a header that claims gzip on a
 *       plain body is ignored instead of blowing up in GZIPInputStream.</li>
 *   <li><b>Strip a UTF-8 BOM.</b> Some proxies prepend one; Gson then sees
 *       U+FEFF and fails at column 1-8.</li>
 *   <li><b>Let callers classify the payload.</b> {@link #looksLikeJson}
 *       plus {@link #preview} turn "unparseable HTML/XML error page" into a
 *       one-line warning instead of a stack trace.</li>
 * </ol>
 */
public final class HttpBody {

    private HttpBody() {}

    /**
     * Wraps a raw response stream, decompressing when the bytes say so.
     * Header-independent, so both "gzip bytes with no header" and
     * "plain bytes with a stale gzip header" are handled.
     */
    public static InputStream decompress(InputStream raw) throws IOException {
        InputStream in = (raw instanceof BufferedInputStream)
                ? raw : new BufferedInputStream(raw, 32768);
        in.mark(8);
        int b0 = in.read();
        int b1 = in.read();
        in.reset();
        if (b0 == 0x1f && b1 == 0x8b) {
            return new GZIPInputStream(in, 16384);
        }
        if (b0 == 0x78 && (b1 == 0x01 || b1 == 0x9c || b1 == 0xda)) {
            return new InflaterInputStream(in);
        }
        return in;
    }

    /** Reads the whole body as UTF-8, decompressing by sniffed magic bytes. */
    public static String read(HttpURLConnection conn) throws IOException {
        String enc = conn.getContentEncoding();
        InputStream raw = conn.getInputStream();
        InputStream in;
        try {
            in = decompress(raw);
            if (in == raw
                    && enc != null
                    && enc.toLowerCase(java.util.Locale.ROOT).contains("deflate")) {
                // No recognisable magic but the header insists on deflate.
                in = new InflaterInputStream(raw);
            }
        } catch (IOException e) {
            raw.close();
            throw e;
        }

        StringBuilder sb = new StringBuilder(65536);
        try (BufferedReader br = new BufferedReader(
                new InputStreamReader(in, StandardCharsets.UTF_8), 16384)) {
            char[] buf = new char[16384];
            int n;
            while ((n = br.read(buf)) != -1) {
                sb.append(buf, 0, n);
            }
        }
        return stripBom(sb.toString());
    }

    /** Gson reader that tolerates the sloppiness Overpass actually emits. */
    public static com.google.gson.stream.JsonReader jsonReader(String json) {
        com.google.gson.stream.JsonReader r =
                new com.google.gson.stream.JsonReader(new StringReader(json));
        r.setLenient(true);
        return r;
    }

    /** Drops a leading UTF-8 BOM, if any. */
    public static String stripBom(String s) {
        if (s != null && !s.isEmpty() && s.charAt(0) == '\uFEFF') {
            return s.substring(1);
        }
        return s;
    }

    /** True when the payload starts with '{' or '[' after whitespace/BOM. */
    public static boolean looksLikeJson(String s) {
        if (s == null) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\uFEFF' || Character.isWhitespace(c)) continue;
            return c == '{' || c == '[';
        }
        return false;
    }

    /** Single-line, control-char-escaped preview for log messages. */
    public static String preview(String s, int n) {
        if (s == null) return "<null>";
        int limit = Math.min(n, s.length());
        StringBuilder sb = new StringBuilder(limit + 8);
        for (int i = 0; i < limit; i++) {
            char c = s.charAt(i);
            if (c == '\n') sb.append("\\n");
            else if (c == '\r') sb.append("\\r");
            else if (c == '\t') sb.append(' ');
            else if (c < 0x20 || c == 0x7f) sb.append('?');
            else sb.append(c);
        }
        if (s.length() > limit) sb.append("...");
        return sb.toString();
    }

    /** Length + preview, for {@code LOGGER.warn("... {}", HttpBody.describe(body))}. */
    public static String describe(String s, int n) {
        return (s == null ? 0 : s.length()) + " chars: [" + preview(s, n) + "]";
    }
}
