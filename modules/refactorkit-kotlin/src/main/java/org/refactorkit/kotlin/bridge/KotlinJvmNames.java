package org.refactorkit.kotlin.bridge;

/** Shared grammar for JVM names that the Kotlin evidence producers and parser support. */
public final class KotlinJvmNames {
    public static final String IDENTIFIER = "[\\p{L}_][\\p{L}\\p{Nd}_]*";
    public static final String BINARY_NAME = IDENTIFIER + "(?:[.$]" + IDENTIFIER + ")*";
    public static final String MEMBER_NAME = IDENTIFIER + "(?:[$][\\p{L}\\p{Nd}_]+)?";
    public static final String RAW_MEMBER_NAME = "[\\p{L}_$][\\p{L}\\p{Nd}_$]*";
    public static final String IMPORT_NAME = IDENTIFIER + "(?:\\." + IDENTIFIER + ")+";
    public static final String INTERNAL_NAME = "[\\p{L}\\p{Nd}_$/]+";

    /** Exact escaped spelling for read-only source navigation with separate JVM evidence. */
    public static boolean isEscapedSourceName(String name, String spelling) {
        return spelling.equals("`" + name + "`") &&
            name.codePoints().anyMatch(character -> !Character.isWhitespace(character)) &&
            name.codePoints().noneMatch(character -> Character.isISOControl(character) ||
                ".;[/`".indexOf(character) >= 0);
    }

    private KotlinJvmNames() {}
}
