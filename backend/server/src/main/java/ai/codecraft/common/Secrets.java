package ai.codecraft.common;

/** Masking helper for records whose {@code toString()} would otherwise expose credentials. */
public final class Secrets {
    private static final String MASK = "****";

    private Secrets() {}

    public static String mask(String value) {
        return value == null || value.isEmpty() ? value : MASK;
    }
}
