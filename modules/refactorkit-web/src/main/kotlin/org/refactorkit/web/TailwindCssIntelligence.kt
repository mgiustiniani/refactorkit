package org.refactorkit.web

import org.refactorkit.core.Diagnostic
import org.refactorkit.core.ProtocolPath
import org.refactorkit.core.SourceLocation
import org.refactorkit.core.StdioLspClient
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

data class TailwindThemeTokens(
    val colors: Map<String, String> = emptyMap(),
    val fonts: Map<String, String> = emptyMap(),
    val radii: Map<String, String> = emptyMap(),
    val spacing: Map<String, String> = emptyMap(),
)

data class TailwindWorkspaceProfile(
    val enabled: Boolean,
    val source: String?,
    val themeTokens: TailwindThemeTokens,
)

data class ResolvedTailwindUtility(
    val rawToken: String,
    val variants: List<String>,
    val variantKey: String,
    val baseUtility: String,
    val important: Boolean,
    val declarations: List<Pair<String, String>>,
    val conflictGroup: String?,
    val themeVariableNote: String? = null,
) {
    fun renderCssBlock(): String {
        val impSuffix = if (important) " !important" else ""
        val declText = declarations.joinToString("\n") { (prop, value) -> "  $prop: $value$impSuffix;" }
        val pseudoSuffix = variants.mapNotNull { PSEUDO_VARIANTS[it] }.joinToString("")
        val escapedClass = escapeCssClassSelector(rawToken)
        val mediaWrappers = variants.mapNotNull { MEDIA_VARIANTS[it] }
        val ruleBody = ".$escapedClass$pseudoSuffix {\n$declText\n}"
        if (mediaWrappers.isEmpty()) return ruleBody
        var current = ruleBody
        for (media in mediaWrappers.asReversed()) {
            val indented = current.lines().joinToString("\n") { "  $it" }
            current = "$media {\n$indented\n}"
        }
        return current
    }

    fun renderHoverMarkdown(): String = buildString {
        append("**Tailwind CSS Utility** `").append(rawToken).append('`')
        if (variants.isNotEmpty()) {
            append(" *(variants: `").append(variants.joinToString(":")).append("`)*")
        }
        if (!themeVariableNote.isNullOrBlank()) {
            append("\n\n").append(themeVariableNote)
        }
        append("\n\n```css\n").append(renderCssBlock()).append("\n```")
    }

    companion object {
        private val MEDIA_VARIANTS = mapOf(
            "sm" to "@media (min-width: 640px)",
            "md" to "@media (min-width: 768px)",
            "lg" to "@media (min-width: 1024px)",
            "xl" to "@media (min-width: 1280px)",
            "2xl" to "@media (min-width: 1536px)",
            "dark" to "@media (prefers-color-scheme: dark)",
            "motion-safe" to "@media (prefers-reduced-motion: no-preference)",
            "motion-reduce" to "@media (prefers-reduced-motion: reduce)",
        )

        private val PSEUDO_VARIANTS = mapOf(
            "hover" to ":hover",
            "focus" to ":focus",
            "focus-within" to ":focus-within",
            "focus-visible" to ":focus-visible",
            "active" to ":active",
            "visited" to ":visited",
            "disabled" to ":disabled",
            "enabled" to ":enabled",
            "checked" to ":checked",
            "first" to ":first-child",
            "last" to ":last-child",
            "odd" to ":nth-child(odd)",
            "even" to ":nth-child(even)",
            "empty" to ":empty",
            "placeholder" to "::placeholder",
            "before" to "::before",
            "after" to "::after",
        )

        private fun escapeCssClassSelector(raw: String): String = buildString(raw.length + 4) {
            for (ch in raw) {
                if (ch in ":[]()/%.!@#") append('\\')
                append(ch)
            }
        }
    }
}

/**
 * Workspace-aware Tailwind CSS v3 & v4 semantic intelligence:
 * - auto-detects `tailwind.config.*`, `package.json` `"tailwindcss"`, `@import "tailwindcss"`,
 *   `@tailwind`, and Tailwind v4 `@theme { ... }` blocks;
 * - resolves CSS rule previews on Hover (including responsive/state variants and arbitrary values);
 * - provides utility class completions (augmented with workspace `@theme` tokens);
 * - detects conflicting utilities (`tailwind.conflicting-utilities`) within the same variant scope.
 */
object TailwindCssIntelligence {
    private const val MAX_DISK_PROBE_BYTES = 256 * 1024L
    private val CONFIG_FILENAMES = listOf(
        "tailwind.config.js",
        "tailwind.config.ts",
        "tailwind.config.mjs",
        "tailwind.config.cjs",
    )
    private val TAILWIND_DIRECTIVE_REGEX = Regex(
        """@import\s+['"]tailwindcss(?:/[^'"]*)?['"]|@tailwind\s+(?:base|components|utilities)|@theme(?:\s+inline)?\s*\{""",
    )

    fun detectWorkspaceProfile(
        workspaceRoot: Path,
        syncedDocuments: Map<Path, String>,
        stylesheets: List<Pair<Path, CssStylesheetAst>>,
    ): TailwindWorkspaceProfile {
        var detectedSource: String? = null

        for ((path, text) in syncedDocuments) {
            val fileName = path.fileName?.toString()?.lowercase().orEmpty()
            if (fileName in CONFIG_FILENAMES) {
                detectedSource = ProtocolPath.serialize(path)
                break
            }
            if ((WebWorkspaceSemanticClient.isCssPath(path) || WebWorkspaceSemanticClient.isHtmlPath(path)) &&
                TAILWIND_DIRECTIVE_REGEX.containsMatchIn(text)
            ) {
                detectedSource = ProtocolPath.serialize(path)
                break
            }
        }

        if (detectedSource == null) {
            val rootNorm = workspaceRoot.toAbsolutePath().normalize()
            for (cfg in CONFIG_FILENAMES) {
                val candidate = rootNorm.resolve(cfg).normalize()
                if (candidate.startsWith(rootNorm) && Files.isRegularFile(candidate) && !Files.isSymbolicLink(candidate)) {
                    detectedSource = cfg
                    break
                }
            }
            if (detectedSource == null) {
                val pkgJson = rootNorm.resolve("package.json").normalize()
                if (pkgJson.startsWith(rootNorm) && Files.isRegularFile(pkgJson) && !Files.isSymbolicLink(pkgJson)) {
                    val size = runCatching { Files.size(pkgJson) }.getOrDefault(Long.MAX_VALUE)
                    if (size in 1..MAX_DISK_PROBE_BYTES) {
                        val content = runCatching { Files.readString(pkgJson, StandardCharsets.UTF_8) }.getOrNull()
                        if (content != null && content.contains("\"tailwindcss\"")) {
                            detectedSource = "package.json"
                        }
                    }
                }
            }
        }

        val colors = LinkedHashMap<String, String>()
        val fonts = LinkedHashMap<String, String>()
        val radii = LinkedHashMap<String, String>()
        val spacing = LinkedHashMap<String, String>()

        for ((_, css) in stylesheets) {
            for (rule in css.allRules) {
                val isThemeRule = rule.kind == CssRuleKind.AT_RULE && rule.atKeyword == "theme"
                if (!isThemeRule) continue
                for (decl in rule.declarations) {
                    val prop = decl.property.trim()
                    val value = decl.value.trim()
                    when {
                        prop.startsWith("--color-") && prop.length > 8 ->
                            colors.putIfAbsent(prop.removePrefix("--color-"), value)
                        prop.startsWith("--font-") && prop.length > 7 ->
                            fonts.putIfAbsent(prop.removePrefix("--font-"), value)
                        prop.startsWith("--radius-") && prop.length > 9 ->
                            radii.putIfAbsent(prop.removePrefix("--radius-"), value)
                        prop.startsWith("--spacing-") && prop.length > 10 ->
                            spacing.putIfAbsent(prop.removePrefix("--spacing-"), value)
                    }
                }
            }
        }

        if (detectedSource == null && (colors.isNotEmpty() || fonts.isNotEmpty() || radii.isNotEmpty() || spacing.isNotEmpty())) {
            detectedSource = "@theme"
        }

        return TailwindWorkspaceProfile(
            enabled = detectedSource != null,
            source = detectedSource,
            themeTokens = TailwindThemeTokens(colors = colors, fonts = fonts, radii = radii, spacing = spacing),
        )
    }

    fun resolveUtility(
        rawToken: String,
        profile: TailwindWorkspaceProfile,
    ): ResolvedTailwindUtility? {
        if (!profile.enabled) return null
        val trimmed = rawToken.trim()
        if (trimmed.isEmpty() || trimmed.length > 96) return null

        val (variants, coreWithModifiers) = splitVariants(trimmed)
        if (coreWithModifiers.isEmpty()) return null

        var base = coreWithModifiers
        var important = false
        if (base.startsWith("!")) {
            important = true
            base = base.removePrefix("!")
        } else if (base.endsWith("!")) {
            important = true
            base = base.removeSuffix("!")
        }
        if (base.isEmpty()) return null

        val resolved = resolveBaseUtility(base, profile.themeTokens) ?: return null
        val variantKey = variants.sorted().joinToString(":")
        return ResolvedTailwindUtility(
            rawToken = trimmed,
            variants = variants,
            variantKey = variantKey,
            baseUtility = base,
            important = important,
            declarations = resolved.declarations,
            conflictGroup = resolved.conflictGroup,
            themeVariableNote = resolved.note,
        )
    }

    fun detectConflicts(
        path: Path,
        tokens: List<HtmlValueToken>,
        profile: TailwindWorkspaceProfile,
    ): List<Diagnostic> {
        if (!profile.enabled || tokens.size < 2) return emptyList()
        val out = ArrayList<Diagnostic>()
        val seenByScopeAndGroup = HashMap<Pair<String, String>, Pair<HtmlValueToken, ResolvedTailwindUtility>>()

        for (tok in tokens) {
            val resolved = resolveUtility(tok.value, profile) ?: continue
            val group = resolved.conflictGroup ?: continue
            val key = resolved.variantKey to group
            val existing = seenByScopeAndGroup[key]
            if (existing == null) {
                seenByScopeAndGroup[key] = tok to resolved
            } else if (existing.first.value != tok.value) {
                val scopeNote = if (resolved.variants.isEmpty()) "base scope" else "variant '${resolved.variants.joinToString(":")}:'"
                out.add(
                    Diagnostic(
                        message = "Conflicting Tailwind CSS utilities '${existing.first.value}' and '${tok.value}' both set '$group' in $scopeNote",
                        severity = Diagnostic.Severity.WARNING,
                        location = SourceLocation(path, tok.range),
                        code = "tailwind.conflicting-utilities",
                    ),
                )
            }
        }
        return out
    }

    fun completionItems(profile: TailwindWorkspaceProfile): List<StdioLspClient.LspCompletionItem> {
        if (!profile.enabled) return emptyList()
        val candidates = LinkedHashSet<String>()
        candidates.addAll(CURATED_COMPLETION_TOKENS)
        for (colorName in profile.themeTokens.colors.keys) {
            candidates.add("bg-$colorName")
            candidates.add("text-$colorName")
            candidates.add("border-$colorName")
            candidates.add("ring-$colorName")
        }
        for (fontName in profile.themeTokens.fonts.keys) {
            candidates.add("font-$fontName")
        }
        for (radiusName in profile.themeTokens.radii.keys) {
            candidates.add("rounded-$radiusName")
        }
        for (spaceName in profile.themeTokens.spacing.keys) {
            candidates.add("p-$spaceName")
            candidates.add("gap-$spaceName")
        }

        return candidates.mapNotNull { token ->
            val resolved = resolveUtility(token, profile) ?: return@mapNotNull null
            val preview = resolved.declarations.joinToString("; ") { (k, v) -> "$k: $v" }
            StdioLspClient.LspCompletionItem(
                label = token,
                kind = "constant",
                detail = "Tailwind CSS — $preview",
                documentation = resolved.renderHoverMarkdown(),
                insertText = token,
                filterText = token,
                sortText = "1_tw_$token",
                replaceRange = null,
            )
        }
    }

    // ── internal resolution helpers ───────────────────────────────────────────

    private data class BaseResolution(
        val declarations: List<Pair<String, String>>,
        val conflictGroup: String?,
        val note: String? = null,
    )

    private fun splitVariants(token: String): Pair<List<String>, String> {
        val variants = ArrayList<String>()
        var bracketDepth = 0
        var segmentStart = 0
        for (i in token.indices) {
            when (token[i]) {
                '[' -> bracketDepth++
                ']' -> if (bracketDepth > 0) bracketDepth--
                ':' -> if (bracketDepth == 0) {
                    val v = token.substring(segmentStart, i)
                    if (v.isEmpty() || !isRecognizedVariant(v)) {
                        return emptyList<String>() to ""
                    }
                    variants.add(v)
                    segmentStart = i + 1
                }
            }
        }
        return variants to token.substring(segmentStart)
    }

    private fun isRecognizedVariant(v: String): Boolean =
        v in RECOGNIZED_VARIANTS || v.startsWith("group-") || v.startsWith("peer-") ||
            v.startsWith("aria-") || v.startsWith("data-") || (v.startsWith("[") && v.endsWith("]"))

    private fun resolveBaseUtility(
        base: String,
        theme: TailwindThemeTokens,
    ): BaseResolution? {
        STATIC_UTILITIES[base]?.let { return it }

        // Spacing utilities (padding, margin, gap)
        val isNegative = base.startsWith("-")
        val unsigned = if (isNegative) base.removePrefix("-") else base
        for ((prefix, props) in SPACING_PREFIXES) {
            if (unsigned.startsWith(prefix)) {
                if (isNegative && !prefix.startsWith("m")) continue
                val scaleKey = unsigned.removePrefix(prefix)
                val rawValue = resolveSpacingScale(scaleKey, theme) ?: continue
                if (isNegative && rawValue == "auto") continue
                val finalVal = if (isNegative && rawValue != "0px") "-$rawValue" else rawValue
                val group = if (props.size == 1) props.single() else prefix.trimEnd('-')
                return BaseResolution(props.map { it to finalVal }, conflictGroup = group)
            }
        }

        // Sizing utilities (w-*, h-*, min-w-*, max-w-*, min-h-*, max-h-*, size-*)
        for ((prefix, props) in SIZING_PREFIXES) {
            if (base.startsWith(prefix)) {
                val scaleKey = base.removePrefix(prefix)
                val sizeVal = resolveSizeValue(prefix, scaleKey, theme) ?: continue
                val group = if (props.size == 1) props.single() else "size"
                return BaseResolution(props.map { it to sizeVal }, conflictGroup = group)
            }
        }

        // Custom @theme font-family & border-radius
        if (base.startsWith("font-")) {
            val fontKey = base.removePrefix("font-")
            val customFont = theme.fonts[fontKey]
            if (customFont != null) {
                return BaseResolution(
                    declarations = listOf("font-family" to "var(--font-$fontKey)"),
                    conflictGroup = "font-family",
                    note = "Custom `@theme` token `--font-$fontKey: $customFont`",
                )
            }
        }
        if (base == "rounded" || base.startsWith("rounded-")) {
            val radiusKey = if (base == "rounded") "DEFAULT" else base.removePrefix("rounded-")
            val customRadius = theme.radii[radiusKey]
            if (customRadius != null) {
                return BaseResolution(
                    declarations = listOf("border-radius" to "var(--radius-$radiusKey)"),
                    conflictGroup = "border-radius",
                    note = "Custom `@theme` token `--radius-$radiusKey: $customRadius`",
                )
            }
            val arb = extractArbitraryValue(radiusKey)
            if (arb != null) {
                return BaseResolution(listOf("border-radius" to arb), conflictGroup = "border-radius")
            }
        }

        // Color utilities: bg-*, text-*, border-*, ring-*
        for ((prefix, cssProp, group) in COLOR_PREFIXES) {
            if (base.startsWith(prefix)) {
                val rawColorSpec = base.removePrefix(prefix)
                val colorKey = rawColorSpec.substringBefore('/')
                val alphaSuffix = rawColorSpec.substringAfter('/', "").takeIf { it.isNotEmpty() }
                val customColor = theme.colors[colorKey]
                if (customColor != null) {
                    return BaseResolution(
                        declarations = listOf(cssProp to "var(--color-$colorKey)"),
                        conflictGroup = group,
                        note = "Custom `@theme` token `--color-$colorKey: $customColor`",
                    )
                }
                val paletteHex = resolveColorPalette(colorKey)
                if (paletteHex != null) {
                    val rendered = if (alphaSuffix != null) "$paletteHex /* opacity $alphaSuffix% */" else paletteHex
                    return BaseResolution(listOf(cssProp to rendered), conflictGroup = group)
                }
                val arb = extractArbitraryValue(colorKey)
                if (arb != null && (prefix != "text-" || looksLikeCssColor(arb))) {
                    return BaseResolution(listOf(cssProp to arb), conflictGroup = group)
                }
            }
        }

        // Arbitrary text size `text-[15px]`
        if (base.startsWith("text-")) {
            val arb = extractArbitraryValue(base.removePrefix("text-"))
            if (arb != null && !looksLikeCssColor(arb)) {
                return BaseResolution(listOf("font-size" to arb), conflictGroup = "font-size")
            }
        }

        // Opacity, z-index, duration, grid-cols
        if (base.startsWith("opacity-")) {
            val key = base.removePrefix("opacity-")
            val num = key.toIntOrNull()
            if (num != null && num in 0..100) {
                val formatted = if (num == 100) "1" else if (num == 0) "0" else "${num / 100.0}"
                return BaseResolution(listOf("opacity" to formatted), conflictGroup = "opacity")
            }
        }
        if (base.startsWith("z-")) {
            val key = base.removePrefix("z-")
            val zVal = if (key == "auto") "auto" else key.toIntOrNull()?.toString() ?: extractArbitraryValue(key)
            if (zVal != null) {
                return BaseResolution(listOf("z-index" to zVal), conflictGroup = "z-index")
            }
        }
        if (base.startsWith("grid-cols-")) {
            val key = base.removePrefix("grid-cols-")
            val cols = key.toIntOrNull()
            if (cols != null && cols in 1..12) {
                return BaseResolution(
                    listOf("grid-template-columns" to "repeat($cols, minmax(0, 1fr))"),
                    conflictGroup = "grid-template-columns",
                )
            }
        }
        if (base.startsWith("duration-")) {
            val ms = base.removePrefix("duration-").toIntOrNull()
            if (ms != null) {
                return BaseResolution(listOf("transition-duration" to "${ms}ms"), conflictGroup = "transition-duration")
            }
        }

        return null
    }

    private fun resolveSpacingScale(key: String, theme: TailwindThemeTokens): String? {
        theme.spacing[key]?.let { return it }
        SPACING_SCALE[key]?.let { return it }
        return extractArbitraryValue(key)
    }

    private fun resolveSizeValue(prefix: String, key: String, theme: TailwindThemeTokens): String? {
        when (key) {
            "full" -> return "100%"
            "screen" -> return if (prefix.contains("h")) "100vh" else "100vw"
            "svh" -> return "100svh"
            "dvh" -> return "100dvh"
            "min" -> return "min-content"
            "max" -> return "max-content"
            "fit" -> return "fit-content"
            "1/2" -> return "50%"
            "1/3" -> return "33.333333%"
            "2/3" -> return "66.666667%"
            "1/4" -> return "25%"
            "2/4" -> return "50%"
            "3/4" -> return "75%"
            "1/5" -> return "20%"
            "2/5" -> return "40%"
            "3/5" -> return "60%"
            "4/5" -> return "80%"
        }
        if (prefix == "max-w-") {
            MAX_WIDTH_CONTAINERS[key]?.let { return it }
        }
        return resolveSpacingScale(key, theme)
    }

    private fun extractArbitraryValue(raw: String): String? {
        if (!raw.startsWith("[") || !raw.endsWith("]") || raw.length < 3) return null
        return raw.substring(1, raw.length - 1).replace('_', ' ').trim().takeIf { it.isNotEmpty() }
    }

    private fun looksLikeCssColor(value: String): Boolean =
        value.startsWith("#") || value.startsWith("rgb") || value.startsWith("hsl") ||
            value.startsWith("oklch") || value.startsWith("var(--color")

    private fun resolveColorPalette(key: String): String? {
        NAMED_COLORS[key]?.let { return it }
        val dash = key.lastIndexOf('-')
        if (dash <= 0) return null
        val family = key.substring(0, dash)
        val shade = key.substring(dash + 1)
        return PALETTE_SHADES[family]?.get(shade)
    }

    private val RECOGNIZED_VARIANTS = setOf(
        "sm", "md", "lg", "xl", "2xl", "dark", "light",
        "hover", "focus", "focus-within", "focus-visible", "active", "visited",
        "disabled", "enabled", "checked", "first", "last", "odd", "even", "empty",
        "placeholder", "before", "after", "motion-safe", "motion-reduce",
    )

    private val SPACING_PREFIXES: List<Pair<String, List<String>>> = listOf(
        "px-" to listOf("padding-left", "padding-right"),
        "py-" to listOf("padding-top", "padding-bottom"),
        "pt-" to listOf("padding-top"),
        "pr-" to listOf("padding-right"),
        "pb-" to listOf("padding-bottom"),
        "pl-" to listOf("padding-left"),
        "p-" to listOf("padding"),
        "mx-" to listOf("margin-left", "margin-right"),
        "my-" to listOf("margin-top", "margin-bottom"),
        "mt-" to listOf("margin-top"),
        "mr-" to listOf("margin-right"),
        "mb-" to listOf("margin-bottom"),
        "ml-" to listOf("margin-left"),
        "m-" to listOf("margin"),
        "gap-x-" to listOf("column-gap"),
        "gap-y-" to listOf("row-gap"),
        "gap-" to listOf("gap"),
    )

    private val SIZING_PREFIXES: List<Pair<String, List<String>>> = listOf(
        "min-w-" to listOf("min-width"),
        "max-w-" to listOf("max-width"),
        "min-h-" to listOf("min-height"),
        "max-h-" to listOf("max-height"),
        "size-" to listOf("width", "height"),
        "w-" to listOf("width"),
        "h-" to listOf("height"),
    )

    private val COLOR_PREFIXES: List<Triple<String, String, String>> = listOf(
        Triple("bg-", "background-color", "background-color"),
        Triple("text-", "color", "color"),
        Triple("border-", "border-color", "border-color"),
        Triple("ring-", "--tw-ring-color", "ring-color"),
    )

    private val SPACING_SCALE: Map<String, String> = mapOf(
        "0" to "0px",
        "px" to "1px",
        "auto" to "auto",
        "0.5" to "0.125rem /* 2px */",
        "1" to "0.25rem /* 4px */",
        "1.5" to "0.375rem /* 6px */",
        "2" to "0.5rem /* 8px */",
        "2.5" to "0.625rem /* 10px */",
        "3" to "0.75rem /* 12px */",
        "3.5" to "0.875rem /* 14px */",
        "4" to "1rem /* 16px */",
        "5" to "1.25rem /* 20px */",
        "6" to "1.5rem /* 24px */",
        "7" to "1.75rem /* 28px */",
        "8" to "2rem /* 32px */",
        "9" to "2.25rem /* 36px */",
        "10" to "2.5rem /* 40px */",
        "11" to "2.75rem /* 44px */",
        "12" to "3rem /* 48px */",
        "14" to "3.5rem /* 56px */",
        "16" to "4rem /* 64px */",
        "20" to "5rem /* 80px */",
        "24" to "6rem /* 96px */",
        "28" to "7rem /* 112px */",
        "32" to "8rem /* 128px */",
        "36" to "9rem /* 144px */",
        "40" to "10rem /* 160px */",
        "44" to "11rem /* 176px */",
        "48" to "12rem /* 192px */",
        "52" to "13rem /* 208px */",
        "56" to "14rem /* 224px */",
        "60" to "15rem /* 240px */",
        "64" to "16rem /* 256px */",
        "72" to "18rem /* 288px */",
        "80" to "20rem /* 320px */",
        "96" to "24rem /* 384px */",
    )

    private val MAX_WIDTH_CONTAINERS: Map<String, String> = mapOf(
        "none" to "none",
        "xs" to "20rem /* 320px */",
        "sm" to "24rem /* 384px */",
        "md" to "28rem /* 448px */",
        "lg" to "32rem /* 512px */",
        "xl" to "36rem /* 576px */",
        "2xl" to "42rem /* 672px */",
        "3xl" to "48rem /* 768px */",
        "4xl" to "56rem /* 896px */",
        "5xl" to "64rem /* 1024px */",
        "6xl" to "72rem /* 1152px */",
        "7xl" to "80rem /* 1280px */",
        "prose" to "65ch",
    )

    private val STATIC_UTILITIES: Map<String, BaseResolution> = buildMap {
        // Display
        put("block", BaseResolution(listOf("display" to "block"), "display"))
        put("inline-block", BaseResolution(listOf("display" to "inline-block"), "display"))
        put("inline", BaseResolution(listOf("display" to "inline"), "display"))
        put("flex", BaseResolution(listOf("display" to "flex"), "display"))
        put("inline-flex", BaseResolution(listOf("display" to "inline-flex"), "display"))
        put("grid", BaseResolution(listOf("display" to "grid"), "display"))
        put("inline-grid", BaseResolution(listOf("display" to "inline-grid"), "display"))
        put("table", BaseResolution(listOf("display" to "table"), "display"))
        put("contents", BaseResolution(listOf("display" to "contents"), "display"))
        put("flow-root", BaseResolution(listOf("display" to "flow-root"), "display"))
        put("hidden", BaseResolution(listOf("display" to "none"), "display"))

        // Position
        put("static", BaseResolution(listOf("position" to "static"), "position"))
        put("fixed", BaseResolution(listOf("position" to "fixed"), "position"))
        put("absolute", BaseResolution(listOf("position" to "absolute"), "position"))
        put("relative", BaseResolution(listOf("position" to "relative"), "position"))
        put("sticky", BaseResolution(listOf("position" to "sticky"), "position"))

        // Flexbox & Grid alignment
        put("flex-row", BaseResolution(listOf("flex-direction" to "row"), "flex-direction"))
        put("flex-row-reverse", BaseResolution(listOf("flex-direction" to "row-reverse"), "flex-direction"))
        put("flex-col", BaseResolution(listOf("flex-direction" to "column"), "flex-direction"))
        put("flex-col-reverse", BaseResolution(listOf("flex-direction" to "column-reverse"), "flex-direction"))
        put("flex-wrap", BaseResolution(listOf("flex-wrap" to "wrap"), "flex-wrap"))
        put("flex-wrap-reverse", BaseResolution(listOf("flex-wrap" to "wrap-reverse"), "flex-wrap"))
        put("flex-nowrap", BaseResolution(listOf("flex-wrap" to "nowrap"), "flex-wrap"))
        put("flex-1", BaseResolution(listOf("flex" to "1 1 0%"), "flex"))
        put("flex-auto", BaseResolution(listOf("flex" to "1 1 auto"), "flex"))
        put("flex-initial", BaseResolution(listOf("flex" to "0 1 auto"), "flex"))
        put("flex-none", BaseResolution(listOf("flex" to "none"), "flex"))
        put("grow", BaseResolution(listOf("flex-grow" to "1"), "flex-grow"))
        put("grow-0", BaseResolution(listOf("flex-grow" to "0"), "flex-grow"))
        put("shrink", BaseResolution(listOf("flex-shrink" to "1"), "flex-shrink"))
        put("shrink-0", BaseResolution(listOf("flex-shrink" to "0"), "flex-shrink"))

        put("items-start", BaseResolution(listOf("align-items" to "flex-start"), "align-items"))
        put("items-end", BaseResolution(listOf("align-items" to "flex-end"), "align-items"))
        put("items-center", BaseResolution(listOf("align-items" to "center"), "align-items"))
        put("items-baseline", BaseResolution(listOf("align-items" to "baseline"), "align-items"))
        put("items-stretch", BaseResolution(listOf("align-items" to "stretch"), "align-items"))

        put("justify-start", BaseResolution(listOf("justify-content" to "flex-start"), "justify-content"))
        put("justify-end", BaseResolution(listOf("justify-content" to "flex-end"), "justify-content"))
        put("justify-center", BaseResolution(listOf("justify-content" to "center"), "justify-content"))
        put("justify-between", BaseResolution(listOf("justify-content" to "space-between"), "justify-content"))
        put("justify-around", BaseResolution(listOf("justify-content" to "space-around"), "justify-content"))
        put("justify-evenly", BaseResolution(listOf("justify-content" to "space-evenly"), "justify-content"))

        // Typography
        put("text-left", BaseResolution(listOf("text-align" to "left"), "text-align"))
        put("text-center", BaseResolution(listOf("text-align" to "center"), "text-align"))
        put("text-right", BaseResolution(listOf("text-align" to "right"), "text-align"))
        put("text-justify", BaseResolution(listOf("text-align" to "justify"), "text-align"))
        put("text-start", BaseResolution(listOf("text-align" to "start"), "text-align"))
        put("text-end", BaseResolution(listOf("text-align" to "end"), "text-align"))

        put("text-xs", BaseResolution(listOf("font-size" to "0.75rem", "line-height" to "1rem"), "font-size"))
        put("text-sm", BaseResolution(listOf("font-size" to "0.875rem", "line-height" to "1.25rem"), "font-size"))
        put("text-base", BaseResolution(listOf("font-size" to "1rem", "line-height" to "1.5rem"), "font-size"))
        put("text-lg", BaseResolution(listOf("font-size" to "1.125rem", "line-height" to "1.75rem"), "font-size"))
        put("text-xl", BaseResolution(listOf("font-size" to "1.25rem", "line-height" to "1.75rem"), "font-size"))
        put("text-2xl", BaseResolution(listOf("font-size" to "1.5rem", "line-height" to "2rem"), "font-size"))
        put("text-3xl", BaseResolution(listOf("font-size" to "1.875rem", "line-height" to "2.25rem"), "font-size"))
        put("text-4xl", BaseResolution(listOf("font-size" to "2.25rem", "line-height" to "2.5rem"), "font-size"))
        put("text-5xl", BaseResolution(listOf("font-size" to "3rem", "line-height" to "1"), "font-size"))

        put("font-thin", BaseResolution(listOf("font-weight" to "100"), "font-weight"))
        put("font-extralight", BaseResolution(listOf("font-weight" to "200"), "font-weight"))
        put("font-light", BaseResolution(listOf("font-weight" to "300"), "font-weight"))
        put("font-normal", BaseResolution(listOf("font-weight" to "400"), "font-weight"))
        put("font-medium", BaseResolution(listOf("font-weight" to "500"), "font-weight"))
        put("font-semibold", BaseResolution(listOf("font-weight" to "600"), "font-weight"))
        put("font-bold", BaseResolution(listOf("font-weight" to "700"), "font-weight"))
        put("font-extrabold", BaseResolution(listOf("font-weight" to "800"), "font-weight"))
        put("font-black", BaseResolution(listOf("font-weight" to "900"), "font-weight"))
        put("font-sans", BaseResolution(listOf("font-family" to "ui-sans-serif, system-ui, sans-serif"), "font-family"))
        put("font-serif", BaseResolution(listOf("font-family" to "ui-serif, Georgia, serif"), "font-family"))
        put("font-mono", BaseResolution(listOf("font-family" to "ui-monospace, SFMono-Regular, monospace"), "font-family"))

        put("italic", BaseResolution(listOf("font-style" to "italic"), "font-style"))
        put("not-italic", BaseResolution(listOf("font-style" to "normal"), "font-style"))
        put("uppercase", BaseResolution(listOf("text-transform" to "uppercase"), "text-transform"))
        put("lowercase", BaseResolution(listOf("text-transform" to "lowercase"), "text-transform"))
        put("capitalize", BaseResolution(listOf("text-transform" to "capitalize"), "text-transform"))
        put("underline", BaseResolution(listOf("text-decoration-line" to "underline"), "text-decoration"))
        put("line-through", BaseResolution(listOf("text-decoration-line" to "line-through"), "text-decoration"))
        put("no-underline", BaseResolution(listOf("text-decoration-line" to "none"), "text-decoration"))
        put("truncate", BaseResolution(listOf("overflow" to "hidden", "text-overflow" to "ellipsis", "white-space" to "nowrap"), null))

        // Borders, Radius & Shadows
        put("border", BaseResolution(listOf("border-width" to "1px"), "border-width"))
        put("border-0", BaseResolution(listOf("border-width" to "0px"), "border-width"))
        put("border-2", BaseResolution(listOf("border-width" to "2px"), "border-width"))
        put("border-4", BaseResolution(listOf("border-width" to "4px"), "border-width"))
        put("border-8", BaseResolution(listOf("border-width" to "8px"), "border-width"))
        put("border-t", BaseResolution(listOf("border-top-width" to "1px"), "border-top-width"))
        put("border-r", BaseResolution(listOf("border-right-width" to "1px"), "border-right-width"))
        put("border-b", BaseResolution(listOf("border-bottom-width" to "1px"), "border-bottom-width"))
        put("border-l", BaseResolution(listOf("border-left-width" to "1px"), "border-left-width"))

        put("rounded-none", BaseResolution(listOf("border-radius" to "0px"), "border-radius"))
        put("rounded-sm", BaseResolution(listOf("border-radius" to "0.125rem /* 2px */"), "border-radius"))
        put("rounded", BaseResolution(listOf("border-radius" to "0.25rem /* 4px */"), "border-radius"))
        put("rounded-md", BaseResolution(listOf("border-radius" to "0.375rem /* 6px */"), "border-radius"))
        put("rounded-lg", BaseResolution(listOf("border-radius" to "0.5rem /* 8px */"), "border-radius"))
        put("rounded-xl", BaseResolution(listOf("border-radius" to "0.75rem /* 12px */"), "border-radius"))
        put("rounded-2xl", BaseResolution(listOf("border-radius" to "1rem /* 16px */"), "border-radius"))
        put("rounded-3xl", BaseResolution(listOf("border-radius" to "1.5rem /* 24px */"), "border-radius"))
        put("rounded-full", BaseResolution(listOf("border-radius" to "9999px"), "border-radius"))

        put("shadow-none", BaseResolution(listOf("box-shadow" to "0 0 #0000"), "box-shadow"))
        put("shadow-sm", BaseResolution(listOf("box-shadow" to "0 1px 2px 0 rgb(0 0 0 / 0.05)"), "box-shadow"))
        put("shadow", BaseResolution(listOf("box-shadow" to "0 1px 3px 0 rgb(0 0 0 / 0.1), 0 1px 2px -1px rgb(0 0 0 / 0.1)"), "box-shadow"))
        put("shadow-md", BaseResolution(listOf("box-shadow" to "0 4px 6px -1px rgb(0 0 0 / 0.1), 0 2px 4px -2px rgb(0 0 0 / 0.1)"), "box-shadow"))
        put("shadow-lg", BaseResolution(listOf("box-shadow" to "0 10px 15px -3px rgb(0 0 0 / 0.1), 0 4px 6px -4px rgb(0 0 0 / 0.1)"), "box-shadow"))
        put("shadow-xl", BaseResolution(listOf("box-shadow" to "0 20px 25px -5px rgb(0 0 0 / 0.1), 0 8px 10px -6px rgb(0 0 0 / 0.1)"), "box-shadow"))

        // Overflow, Cursor & Transitions
        put("overflow-auto", BaseResolution(listOf("overflow" to "auto"), "overflow"))
        put("overflow-hidden", BaseResolution(listOf("overflow" to "hidden"), "overflow"))
        put("overflow-visible", BaseResolution(listOf("overflow" to "visible"), "overflow"))
        put("overflow-scroll", BaseResolution(listOf("overflow" to "scroll"), "overflow"))
        put("cursor-pointer", BaseResolution(listOf("cursor" to "pointer"), "cursor"))
        put("cursor-default", BaseResolution(listOf("cursor" to "default"), "cursor"))
        put("cursor-not-allowed", BaseResolution(listOf("cursor" to "not-allowed"), "cursor"))
        put("select-none", BaseResolution(listOf("user-select" to "none"), "user-select"))
        put("select-text", BaseResolution(listOf("user-select" to "text"), "user-select"))
        put("pointer-events-none", BaseResolution(listOf("pointer-events" to "none"), "pointer-events"))
        put("pointer-events-auto", BaseResolution(listOf("pointer-events" to "auto"), "pointer-events"))
        put("transition", BaseResolution(listOf("transition-property" to "color, background-color, border-color, opacity, box-shadow, transform", "transition-duration" to "150ms"), "transition"))
        put("transition-all", BaseResolution(listOf("transition-property" to "all", "transition-duration" to "150ms"), "transition"))
        put("transition-colors", BaseResolution(listOf("transition-property" to "color, background-color, border-color", "transition-duration" to "150ms"), "transition"))
    }

    private val NAMED_COLORS: Map<String, String> = mapOf(
        "transparent" to "transparent",
        "current" to "currentColor",
        "inherit" to "inherit",
        "black" to "#000000",
        "white" to "#ffffff",
    )

    private val PALETTE_SHADES: Map<String, Map<String, String>> = mapOf(
        "slate" to mapOf("50" to "#f8fafc", "100" to "#f1f5f9", "200" to "#e2e8f0", "300" to "#cbd5e1", "400" to "#94a3b8", "500" to "#64748b", "600" to "#475569", "700" to "#334155", "800" to "#1e293b", "900" to "#0f172a", "950" to "#020617"),
        "gray" to mapOf("50" to "#f9fafb", "100" to "#f3f4f6", "200" to "#e5e7eb", "300" to "#d1d5db", "400" to "#9ca3af", "500" to "#6b7280", "600" to "#4b5563", "700" to "#374151", "800" to "#1f2937", "900" to "#111827", "950" to "#030712"),
        "zinc" to mapOf("50" to "#fafafa", "100" to "#f4f4f5", "200" to "#e4e4e7", "300" to "#d4d4d8", "400" to "#a1a1aa", "500" to "#71717a", "600" to "#52525b", "700" to "#3f3f46", "800" to "#27272a", "900" to "#18181b", "950" to "#09090b"),
        "neutral" to mapOf("50" to "#fafafa", "100" to "#f5f5f5", "200" to "#e5e5e5", "300" to "#d4d4d4", "400" to "#a3a3a3", "500" to "#737373", "600" to "#525252", "700" to "#404040", "800" to "#262626", "900" to "#171717", "950" to "#0a0a0a"),
        "red" to mapOf("50" to "#fef2f2", "100" to "#fee2e2", "200" to "#fecaca", "300" to "#fca5a5", "400" to "#f87171", "500" to "#ef4444", "600" to "#dc2626", "700" to "#b91c1c", "800" to "#991b1b", "900" to "#7f1d1d", "950" to "#450a0a"),
        "orange" to mapOf("50" to "#fff7ed", "100" to "#ffedd5", "200" to "#fed7aa", "300" to "#fdba74", "400" to "#fb923c", "500" to "#f97316", "600" to "#ea580c", "700" to "#c2410c", "800" to "#9a3412", "900" to "#7c2d12", "950" to "#431407"),
        "amber" to mapOf("50" to "#fffbeb", "100" to "#fef3c7", "200" to "#fde68a", "300" to "#fcd34d", "400" to "#fbbf24", "500" to "#f59e0b", "600" to "#d97706", "700" to "#b45309", "800" to "#92400e", "900" to "#78350f", "950" to "#451a03"),
        "yellow" to mapOf("50" to "#fefce8", "100" to "#fef9c3", "200" to "#fef08a", "300" to "#fde047", "400" to "#facc15", "500" to "#eab308", "600" to "#ca8a04", "700" to "#a16207", "800" to "#854d0e", "900" to "#713f12", "950" to "#422006"),
        "green" to mapOf("50" to "#f0fdf4", "100" to "#dcfce7", "200" to "#bbf7d0", "300" to "#86efac", "400" to "#4ade80", "500" to "#22c55e", "600" to "#16a34a", "700" to "#15803d", "800" to "#166534", "900" to "#14532d", "950" to "#052e16"),
        "emerald" to mapOf("50" to "#ecfdf5", "100" to "#d1fae5", "200" to "#a7f3d0", "300" to "#6ee7b7", "400" to "#34d399", "500" to "#10b981", "600" to "#059669", "700" to "#047857", "800" to "#065f46", "900" to "#064e3b", "950" to "#022c22"),
        "teal" to mapOf("50" to "#f0fdfa", "100" to "#ccfbf1", "200" to "#99f6e4", "300" to "#5eead4", "400" to "#2dd4bf", "500" to "#14b8a6", "600" to "#0d9488", "700" to "#0f766e", "800" to "#115e59", "900" to "#134e4a", "950" to "#042f2e"),
        "cyan" to mapOf("50" to "#ecfeff", "100" to "#cffafe", "200" to "#a5f3fc", "300" to "#67e8f9", "400" to "#22d3ee", "500" to "#06b6d4", "600" to "#0891b2", "700" to "#0e7490", "800" to "#155e75", "900" to "#164e63", "950" to "#083344"),
        "sky" to mapOf("50" to "#f0f9ff", "100" to "#e0f2fe", "200" to "#bae6fd", "300" to "#7dd3fc", "400" to "#38bdf8", "500" to "#0ea5e9", "600" to "#0284c7", "700" to "#0369a1", "800" to "#075985", "900" to "#0c4a6e", "950" to "#082f49"),
        "blue" to mapOf("50" to "#eff6ff", "100" to "#dbeafe", "200" to "#bfdbfe", "300" to "#93c5fd", "400" to "#60a5fa", "500" to "#3b82f6", "600" to "#2563eb", "700" to "#1d4ed8", "800" to "#1e40af", "900" to "#1e3a8a", "950" to "#172554"),
        "indigo" to mapOf("50" to "#eef2ff", "100" to "#e0e7ff", "200" to "#c7d2fe", "300" to "#a5b4fc", "400" to "#818cf8", "500" to "#6366f1", "600" to "#4f46e5", "700" to "#4338ca", "800" to "#3730a3", "900" to "#312e81", "950" to "#1e1b4b"),
        "violet" to mapOf("50" to "#f5f3ff", "100" to "#ede9fe", "200" to "#ddd6fe", "300" to "#c4b5fd", "400" to "#a78bfa", "500" to "#8b5cf6", "600" to "#7c3aed", "700" to "#6d28d9", "800" to "#5b21b6", "900" to "#4c1d95", "950" to "#2e1065"),
        "purple" to mapOf("50" to "#faf5ff", "100" to "#f3e8ff", "200" to "#e9d5ff", "300" to "#d8b4fe", "400" to "#c084fc", "500" to "#a855f7", "600" to "#9333ea", "700" to "#7e22ce", "800" to "#6b21a8", "900" to "#581c87", "950" to "#3b0764"),
        "pink" to mapOf("50" to "#fdf2f8", "100" to "#fce7f3", "200" to "#fbcfe8", "300" to "#f9a8d4", "400" to "#f472b6", "500" to "#ec4899", "600" to "#db2777", "700" to "#be185d", "800" to "#9d174d", "900" to "#831843", "950" to "#500724"),
        "rose" to mapOf("50" to "#fff1f2", "100" to "#ffe4e6", "200" to "#fecdd3", "300" to "#fda4af", "400" to "#fb7185", "500" to "#f43f5e", "600" to "#e11d48", "700" to "#be123c", "800" to "#9f1239", "900" to "#881337", "950" to "#4c0519"),
    )

    private val CURATED_COMPLETION_TOKENS: List<String> = listOf(
        "flex", "inline-flex", "grid", "block", "inline-block", "hidden",
        "flex-row", "flex-col", "flex-wrap", "flex-1", "items-center", "items-start", "items-end",
        "justify-between", "justify-center", "justify-start", "justify-end",
        "gap-1", "gap-2", "gap-3", "gap-4", "gap-6", "gap-8",
        "p-2", "p-3", "p-4", "p-6", "px-3", "px-4", "py-2", "py-3",
        "m-0", "mx-auto", "mt-2", "mt-4", "mb-4",
        "w-full", "w-screen", "w-auto", "max-w-md", "max-w-xl", "max-w-4xl", "h-full", "h-screen", "min-h-screen",
        "text-xs", "text-sm", "text-base", "text-lg", "text-xl", "text-2xl",
        "font-normal", "font-medium", "font-semibold", "font-bold", "font-mono",
        "text-left", "text-center", "text-right", "truncate",
        "bg-white", "bg-slate-50", "bg-slate-800", "bg-slate-900", "bg-blue-600", "bg-indigo-600", "bg-emerald-600",
        "text-slate-900", "text-slate-600", "text-slate-100", "text-white", "text-blue-600", "text-red-600",
        "border", "border-slate-200", "border-slate-700", "rounded", "rounded-md", "rounded-lg", "rounded-xl", "rounded-full",
        "shadow-sm", "shadow", "shadow-md", "shadow-lg",
        "relative", "absolute", "fixed", "sticky", "overflow-hidden", "overflow-auto",
        "cursor-pointer", "transition", "transition-colors", "duration-150",
    )
}
