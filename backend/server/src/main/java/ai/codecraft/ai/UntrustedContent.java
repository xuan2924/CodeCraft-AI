package ai.codecraft.ai;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Escapes <untrusted_content> boundary tags before wrapping candidate-controlled text or code. */
public final class UntrustedContent {
    private static final Pattern TAG_PATTERN =
        Pattern.compile("<\\s*(/?)\\s*untrusted_content([^>]*)>", Pattern.CASE_INSENSITIVE);

    private UntrustedContent() {}

    public static String escape(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        Matcher m = TAG_PATTERN.matcher(raw);
        StringBuilder sb = new StringBuilder(raw.length());
        while (m.find()) {
            String replacement = "&lt;" + m.group(1) + "untrusted_content" + m.group(2) + "&gt;";
            m.appendReplacement(sb, Matcher.quoteReplacement(replacement));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    public static String wrap(String raw) {
        return "<untrusted_content>\n" + escape(raw) + "\n</untrusted_content>";
    }
}
