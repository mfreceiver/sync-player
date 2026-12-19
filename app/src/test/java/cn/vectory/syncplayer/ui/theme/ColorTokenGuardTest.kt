package cn.vectory.syncplayer.ui.theme

import androidx.compose.ui.graphics.toArgb
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/**
 * Guards the static tokens that replaced the last two `Color(0x…)` literals written at their
 * point of use (`settings/DebugLogScreen.kt`, `browser/VideoGridItem.kt`).
 *
 * 1. Each token keeps the exact ARGB of the literal it replaced, so light, dark and dynamic
 *    themes render what they rendered before the convergence.
 * 2. `Color(0x…)` stays confined to the token definition files, so a new hardcoded colour
 *    turns the gate red instead of shipping unnoticed.
 *
 * The second guard is a text match on comment-stripped source: it sees a literal written across
 * several lines and ignores the ones inside comments and strings. It needs the production source
 * root, takes it from the system property Gradle sets, and fails, never skips, when no candidate
 * directory is one.
 */
class ColorTokenGuardTest {

    private lateinit var scratch: File

    @Before
    fun setUp() {
        scratch = File(System.getProperty("java.io.tmpdir"), "color-token-guard-${System.nanoTime()}")
    }

    @After
    fun tearDown() {
        scratch.deleteRecursively()
    }

    @Test
    fun `LogLevelWarn keeps the ARGB of the literal it replaced`() {
        assertEquals(0xFFFF9800L, LogLevelWarn.toArgb().toLong() and 0xFFFFFFFFL)
    }

    @Test
    fun `ThumbnailPlaceholder keeps the ARGB of the literal it replaced`() {
        assertEquals(0xFF1A1A1AL, ThumbnailPlaceholder.toArgb().toLong() and 0xFFFFFFFFL)
    }

    @Test
    fun `hardcoded Color literals stay inside the token definition files`() {
        val sourceRoot = resolveMainSourceRoot()
        val sources = guardedSources(sourceRoot)
        assertTrue("no production sources were scanned under $sourceRoot", sources.isNotEmpty())
        val offenders = hardcodedColorLocations(sourceRoot, sources)
        assertTrue("Color(0x…) outside $COLOR_DEFINITION_FILES: $offenders", offenders.isEmpty())
    }

    @Test
    fun `Gradle passes a valid main source root`() {
        val fromGradle = System.getProperty(MAIN_SOURCE_ROOT_PROPERTY) ?: return
        assertTrue(
            "$MAIN_SOURCE_ROOT_PROPERTY=$fromGradle is not a main source root",
            isValidMainSourceRoot(File(fromGradle)),
        )
    }

    // ── Source root resolution ────────────────────────────────────────────────────────────

    @Test
    fun `the source root from the system property is tried first`() {
        val fromGradle = validSourceRoot("from-gradle")
        val saved = System.getProperty(MAIN_SOURCE_ROOT_PROPERTY)
        System.setProperty(MAIN_SOURCE_ROOT_PROPERTY, fromGradle.absolutePath)
        try {
            assertEquals(fromGradle, resolveMainSourceRoot())
        } finally {
            if (saved == null) System.clearProperty(MAIN_SOURCE_ROOT_PROPERTY)
            else System.setProperty(MAIN_SOURCE_ROOT_PROPERTY, saved)
        }
    }

    @Test
    fun `an empty or misplaced directory never shadows the main source root`() {
        val empty = scratch.resolve("empty").apply { mkdirs() }
        val misplaced = misplacedSourceRoot("misplaced")
        val missing = scratch.resolve("missing")
        val real = validSourceRoot("real")

        assertFalse("an empty directory is accepted as the source root", isValidMainSourceRoot(empty))
        assertFalse("a misplaced directory is accepted as the source root", isValidMainSourceRoot(misplaced))
        assertFalse("a missing directory is accepted as the source root", isValidMainSourceRoot(missing))
        assertEquals(real, resolveMainSourceRoot(listOf(empty, misplaced, real)))
    }

    @Test
    fun `resolution fails when no candidate is a main source root`() {
        val empty = scratch.resolve("empty").apply { mkdirs() }
        val misplaced = misplacedSourceRoot("misplaced")
        val missing = scratch.resolve("missing")

        listOf(listOf(empty, misplaced), listOf(missing)).forEach { candidates ->
            val failure = assertThrows(AssertionError::class.java) { resolveMainSourceRoot(candidates) }

            candidates.forEach { candidate ->
                assertTrue(
                    "diagnostic hides $candidate: ${failure.message}",
                    failure.message.orEmpty().contains(candidate.absolutePath),
                )
            }
        }
    }

    // ── Literal scan ───────────────────────────────────────────────────────────────────────

    @Test
    fun `a literal in a screen file is reported at its line`() {
        assertEquals(listOf("screen/Screen.kt:3"), scan("screen/Screen.kt", "val a = 1", "", "val c = $LITERAL"))
    }

    @Test
    fun `a literal split over several lines is reported at the line of Color`() {
        assertEquals(
            listOf("screen/Screen.kt:2"),
            scan("screen/Screen.kt", "val a = 1", "val c = Color(", "    0xFF010203,", ")"),
        )
    }

    @Test
    fun `literals inside comments are not reported`() {
        assertEquals(
            emptyList<String>(),
            scan(
                "screen/Screen.kt",
                "// $LITERAL",
                "/* $LITERAL */",
                "/** $LITERAL */",
                "/* outer /* inner $LITERAL */ still a comment */",
            ),
        )
    }

    @Test
    fun `a comment between Color and its argument does not hide the literal`() {
        assertEquals(
            listOf("screen/Screen.kt:1"),
            scan("screen/Screen.kt", "val c = Color(/* rgb */ 0xFF010203)"),
        )
    }

    // The fixtures of the string tests below spell escape sequences and triple quotes; a raw
    // string can hold neither, which is what the style rule would ask for.
    @Suppress("StringShouldBeRawString")
    @Test
    fun `literals inside strings are not reported`() {
        assertEquals(
            emptyList<String>(),
            scan(
                "screen/Screen.kt",
                "val escaped = \"a \\\" $LITERAL\"",
                "val raw = \"\"\"$LITERAL",
                "$LITERAL\"\"\"",
            ),
        )
    }

    @Suppress("StringShouldBeRawString")
    @Test
    fun `code after a multi-line raw string is still scanned`() {
        assertEquals(
            listOf("screen/Screen.kt:3"),
            scan("screen/Screen.kt", "val raw = \"\"\"a", "b\"\"\"", "val c = $LITERAL"),
        )
    }

    @Suppress("StringShouldBeRawString")
    @Test
    fun `a backslash in a raw string is not an escape`() {
        assertEquals(
            listOf("screen/Screen.kt:1", "screen/Screen.kt:2"),
            scan(
                "screen/Screen.kt",
                "val path = \"\"\"C:\\\"\"\"; val c = $LITERAL",
                "val s = \"\"\"a\\\"b\"\"\"; val d = $LITERAL",
            ),
        )
    }

    @Test
    fun `a string holding comment markers does not hide a literal on the same line`() {
        assertEquals(
            listOf("screen/Screen.kt:1", "screen/Screen.kt:2"),
            scan(
                "screen/Screen.kt",
                "val url = \"http://x\"; val c = $LITERAL",
                "val mask = \"a /* b\"; val c = $LITERAL",
            ),
        )
    }

    @Test
    fun `a comment holding quotes or comment markers does not swallow the next line`() {
        assertEquals(
            listOf("screen/Screen.kt:3"),
            scan(
                "screen/Screen.kt",
                "// it's \" not a string, and /* does not open here",
                "/* \"http://x */",
                "val c = $LITERAL",
            ),
        )
    }

    @Test
    fun `a char literal does not open a string`() {
        assertEquals(
            listOf("screen/Screen.kt:2"),
            scan("screen/Screen.kt", """val quote = '"'; val slash = '\\'""", "val c = $LITERAL"),
        )
    }

    @Test
    fun `identifiers ending in Color are not reported`() {
        assertEquals(
            emptyList<String>(),
            scan(
                "screen/Screen.kt",
                "val a = My$LITERAL",
                "val b = brand$LITERAL",
                "val c = Ω$LITERAL",
                "val d = _Color(0xFF010203)",
            ),
        )
    }

    @Test
    fun `a qualified Color literal is reported`() {
        assertEquals(listOf("screen/Screen.kt:1"), scan("screen/Screen.kt", "val c = graphics.$LITERAL"))
    }

    @Test
    fun `a long literal and a trailing comma are reported`() {
        assertEquals(
            listOf("screen/Screen.kt:1", "screen/Screen.kt:2"),
            scan("screen/Screen.kt", "val a = Color(0XFF010203L)", "val b = Color(0xFF010203,)"),
        )
    }

    @Test
    fun `Compose named colours and a constructor reference are not reported`() {
        assertEquals(
            emptyList<String>(),
            scan(
                "screen/Screen.kt",
                "val a = Color.White",
                "val b = Color.Black.copy(alpha = 0.5f)",
                "val c = ::Color",
            ),
        )
    }

    @Test
    fun `a string template does not hide a literal after it`() {
        assertEquals(
            listOf("screen/Screen.kt:1"),
            scan("screen/Screen.kt", "val s = \"\${1 + 1}\"; val c = $LITERAL"),
        )
    }

    @Test
    fun `a Windows line ending does not shift the line number`() {
        assertEquals(
            listOf("screen/Screen.kt:3"),
            scanText("screen/Screen.kt", "val a = 1\r\nval b = 2\r\nval c = $LITERAL"),
        )
    }

    @Suppress("StringShouldBeRawString")
    @Test
    fun `a raw string ending with four quotes does not hide a same-line literal`() {
        val src = "val s = \"\"\"text\"\"\"\"; val c = $LITERAL"
        assertTrue("stripped hides Color(0x", stripCommentsAndStrings(src).contains("Color(0x"))
        assertEquals(listOf("screen/Screen.kt:1"), scan("screen/Screen.kt", src))
    }

    @Suppress("StringShouldBeRawString")
    @Test
    fun `a raw string ending with six quotes does not swallow the next line`() {
        val src = "val s = \"\"\"text\"\"\"\"\"\"\nval c = $LITERAL"
        assertTrue("stripped hides Color(0x", stripCommentsAndStrings(src).contains("Color(0x"))
        assertEquals(listOf("screen/Screen.kt:2"), scanText("screen/Screen.kt", src))
    }

    @Suppress("StringShouldBeRawString")
    @Test
    fun `a string inside a template expression is not reported`() {
        val src = "val s = \"outer \${format(\"$LITERAL\")} end\""
        assertFalse("stripped exposes Color(0x", stripCommentsAndStrings(src).contains("Color(0x"))
        assertEquals(emptyList<String>(), scan("screen/Screen.kt", src))
    }

    @Suppress("StringShouldBeRawString")
    @Test
    fun `nested strings in a template branch expression are not reported`() {
        val src = "val s = \"outer \${if (a) \"$LITERAL\" else \"\"} end\""
        assertFalse("stripped exposes Color(0x", stripCommentsAndStrings(src).contains("Color(0x"))
        assertEquals(emptyList<String>(), scan("screen/Screen.kt", src))
    }

    @Test
    fun `a literal added right after a template string is reported`() {
        val src = "val s = \"\${x}\" + $LITERAL"
        assertTrue("stripped hides Color(0x", stripCommentsAndStrings(src).contains("Color(0x"))
        assertEquals(listOf("screen/Screen.kt:1"), scan("screen/Screen.kt", src))
    }

    @Suppress("StringShouldBeRawString")
    @Test
    fun `templates inside a multi-line raw string do not trigger or hide the next line`() {
        val src = listOf(
            "val s = \"\"\"",
            "    \${format(\"$LITERAL\")}",
            "    \${if (a) \"\"\"$LITERAL\"\"\" else \"\"}",
            "\"\"\"",
            "val c = $LITERAL",
        ).joinToString("\n")
        val strippedLines = stripCommentsAndStrings(src).lines()
        assertTrue(
            "stripped exposes Color(0x inside raw string",
            strippedLines.take(4).none { it.contains("Color(0x") },
        )
        assertTrue("stripped hides Color(0x after raw string", strippedLines[4].contains("Color(0x"))
        assertEquals(listOf("screen/Screen.kt:5"), scanText("screen/Screen.kt", src))
    }

    @Suppress("StringShouldBeRawString")
    @Test
    fun `braces, char literals, and comments inside a template stay inside the string`() {
        val lines = listOf(
            "val a = \"x \${run { val q = '}'; \"$LITERAL\" }} y\"",
            "val b = \"x \${/* \" */ format(\"$LITERAL\")} y\"",
            "val c = $LITERAL",
        )
        val strippedLines = stripCommentsAndStrings(lines.joinToString("\n")).lines()
        assertFalse("stripped exposes Color(0x in brace/char template", strippedLines[0].contains("Color(0x"))
        assertFalse("stripped exposes Color(0x in comment template", strippedLines[1].contains("Color(0x"))
        assertTrue("stripped hides Color(0x after template lines", strippedLines[2].contains("Color(0x"))
        assertEquals(listOf("screen/Screen.kt:3"), scan("screen/Screen.kt", *lines.toTypedArray()))
    }

    @Suppress("StringShouldBeRawString")
    @Test
    fun `a line comment inside a template ends at its line break`() {
        val lines = listOf(
            "val a = \"x \${ // note \"",
            "    format(\"$LITERAL\")} y\"",
            "val b = \"\"\"x \${ // note \"",
            "    format(\"$LITERAL\")} y\"\"\"",
            "val c = $LITERAL",
        )
        val strippedLines = stripCommentsAndStrings(lines.joinToString("\n")).lines()
        assertTrue(
            "stripped exposes Color(0x inside template line comments",
            strippedLines.take(4).none { it.contains("Color(0x") },
        )
        assertTrue("stripped hides Color(0x after template line comments", strippedLines[4].contains("Color(0x"))
        assertEquals(listOf("screen/Screen.kt:5"), scan("screen/Screen.kt", *lines.toTypedArray()))
    }

    @Test
    fun `a line comment ended by a bare carriage return does not swallow the next line`() {
        val src = "// comment\rval c = $LITERAL"
        assertTrue("stripped hides Color(0x after CR comment", stripCommentsAndStrings(src).contains("Color(0x"))
        assertEquals(listOf("screen/Screen.kt:2"), scanText("screen/Screen.kt", src))
    }

    @Test
    fun `LF, CRLF, and bare CR report the same line number`() {
        listOf("\n", "\r\n", "\r").forEach { eol ->
            val src = "val a = 1${eol}val b = 2${eol}val c = $LITERAL"
            assertTrue("stripped hides Color(0x for eol", stripCommentsAndStrings(src).contains("Color(0x"))
            assertEquals(listOf("screen/Screen.kt:3"), scanText("screen/Screen.kt", src))
        }
    }

    @Suppress("StringShouldBeRawString")
    @Test
    fun `a backslash before a line break in a line string keeps blanking the continuation`() {
        listOf("\n", "\r\n", "\r").forEach { eol ->
            val src = "val s = \"abc\\${eol}$LITERAL\"; val c = $LITERAL"
            val stripped = stripCommentsAndStrings(src)
            assertFalse(
                "stripped exposes Color(0x in continuation",
                stripped.substringBefore("\";").contains("Color(0x"),
            )
            assertTrue("stripped hides Color(0x after string", stripped.substringAfter("\";").contains("Color(0x"))
            assertEquals(listOf("screen/Screen.kt:2"), scanText("screen/Screen.kt", src))
        }
    }

    @Suppress("StringShouldBeRawString")
    @Test
    fun `a plain dollar template or trailing dollar does not escape the closing quote`() {
        val lines = listOf(
            "val a = \"\$name\"; val c = $LITERAL",
            "val b = \"$\"; val d = $LITERAL",
            "val e = \"\\\${\" + $LITERAL",
        )
        val strippedLines = stripCommentsAndStrings(lines.joinToString("\n")).lines()
        assertTrue("stripped hides Color(0x after dollar string", strippedLines.all { it.contains("Color(0x") })
        assertEquals(
            listOf("screen/Screen.kt:1", "screen/Screen.kt:2", "screen/Screen.kt:3"),
            scan("screen/Screen.kt", *lines.toTypedArray()),
        )
    }

    @Test
    fun `the three definition files are not scanned`() {
        val root = validSourceRoot("definition-files")
        write("definition-files/cn/vectory/syncplayer/player/AuroraPlayerUi.kt", LITERAL)
        write("definition-files/cn/vectory/syncplayer/screen/Screen.kt", "val c = $LITERAL")

        assertEquals(
            setOf(
                "cn/vectory/syncplayer/player/AuroraPlayerUi.kt",
                "cn/vectory/syncplayer/screen/Screen.kt",
                "cn/vectory/syncplayer/ui/theme/Color.kt",
                "cn/vectory/syncplayer/ui/theme/Theme.kt",
            ),
            root.walkTopDown().filter { it.isFile }.map { it.relativeTo(root).invariantSeparatorsPath }.toSet(),
        )
        assertEquals(
            setOf("cn/vectory/syncplayer/screen/Screen.kt"),
            guardedSources(root).map { it.relativeTo(root).invariantSeparatorsPath }.toSet(),
        )
        assertEquals(
            listOf("cn/vectory/syncplayer/screen/Screen.kt:1"),
            hardcodedColorLocations(root, guardedSources(root)),
        )
    }

    // ── Multi-dollar interpolation, Unicode boundaries, and java source root ─────────────

    @Test
    fun `multi-dollar line string keeps single dollar brace as literal text`() {
        assertEquals(
            listOf("LineProbe.kt:6"),
            scanText("LineProbe.kt", multiDollarProbeSource(LINE_MULTIDOLLAR_EXPR)),
        )
    }

    @Test
    fun `multi-dollar raw string keeps single dollar brace as literal text`() {
        assertEquals(
            listOf("RawProbe.kt:6"),
            scanText("RawProbe.kt", multiDollarProbeSource(RAW_MULTIDOLLAR_EXPR)),
        )
    }

    @Test
    fun `triple-dollar raw string requires three dollars to open a template`() {
        assertEquals(
            listOf("ThreeProbe.kt:6"),
            scanText("ThreeProbe.kt", multiDollarProbeSource(THREE_MULTIDOLLAR_EXPR)),
        )
    }

    @Test
    fun `multi-dollar threshold opens templates for exact and extra leading dollars`() {
        assertEquals(
            listOf("ThresholdProbe.kt:6"),
            scanText("ThresholdProbe.kt", multiDollarProbeSource(THRESHOLD_MULTIDOLLAR_EXPR)),
        )
    }

    @Test
    fun `multi-dollar line string respects escaped quotes and escaped dollars`() {
        assertEquals(
            listOf("EscapedProbe.kt:6"),
            scanText("EscapedProbe.kt", multiDollarProbeSource(ESCAPED_MULTIDOLLAR_EXPR)),
        )
    }

    @Test
    fun `multi-dollar line string opens a template when enough dollars follow an escape`() {
        assertEquals(
            listOf("EscapedExtraProbe.kt:6"),
            scanText("EscapedExtraProbe.kt", multiDollarProbeSource(ESCAPED_EXTRA_MULTIDOLLAR_EXPR)),
        )
    }

    @Test
    fun `multi-dollar raw string treats a backslash before dollars as literal text`() {
        assertEquals(
            listOf("RawSlashProbe.kt:6"),
            scanText("RawSlashProbe.kt", multiDollarProbeSource(RAW_SLASH_MULTIDOLLAR_EXPR)),
        )
    }

    @Test
    fun `nested multi-dollar strings track their own thresholds and return to outer context`() {
        assertEquals(
            listOf("NestedProbe.kt:6"),
            scanText("NestedProbe.kt", multiDollarProbeSource(NESTED_MULTIDOLLAR_EXPR)),
        )
    }

    @Test
    fun `default single-dollar string keeps escaped dollar brace as literal text`() {
        assertEquals(
            listOf("DefaultProbe.kt:6"),
            scanText("DefaultProbe.kt", multiDollarProbeSource(DEFAULT_DOLLAR_EXPR)),
        )
    }

    @Test
    fun `supplementary Unicode letter before Color is not reported`() {
        assertEquals(
            listOf("BoundaryProbe.kt:13", "BoundaryProbe.kt:14"),
            scanText("BoundaryProbe.kt", BOUNDARY_PROBE_SOURCE),
        )
    }

    @Test
    fun `left boundary checks full Unicode letter and number classes`() {
        assertEquals(
            listOf("PlainBoundary.kt:1", "PlainBoundary.kt:2", "PlainBoundary.kt:5"),
            scan(
                "PlainBoundary.kt",
                "Color(0x01)",
                "\$Color(0x01)",
                "xⅫColor(0x01)",
                "x²Color(0x01)",
                "x‿Color(0x01)",
            ),
        )
    }

    @Test
    fun `source root at src main java scans Kotlin files outside the package tree`() {
        val javaRoot = physicalJavaRoot("scope-java-root")
        write("scope-java-root/ScopeProbe.kt", SCOPE_PROBE_SOURCE)

        val resolved = resolveMainSourceRoot(listOf(javaRoot))
        assertEquals(javaRoot, resolved)
        assertEquals(listOf("ScopeProbe.kt:5"), hardcodedColorLocations(resolved, guardedSources(resolved)))
    }

    @Test
    fun `same trailing path under an extra prefix is not exempted`() {
        val javaRoot = physicalJavaRoot("exemption-specificity")
        write("exemption-specificity/ScopeProbe.kt", SCOPE_PROBE_SOURCE)
        write("exemption-specificity/extra/cn/vectory/syncplayer/ui/theme/Color.kt", "val c = Color(0x01)")

        val resolved = resolveMainSourceRoot(listOf(javaRoot))
        assertEquals(
            listOf("ScopeProbe.kt:5", "extra/cn/vectory/syncplayer/ui/theme/Color.kt:1"),
            hardcodedColorLocations(resolved, guardedSources(resolved)),
        )
    }

    @Test
    fun `guard fails when a marker is missing or all sources are exempted`() {
        val oneMarker = scratch.resolve("one-marker")
        write("one-marker/cn/vectory/syncplayer/ui/theme/Color.kt", "val c = Color(0x01)")
        assertThrows(AssertionError::class.java) { resolveMainSourceRoot(listOf(oneMarker)) }
        assertThrows(AssertionError::class.java) { resolveMainSourceRoot(emptyList()) }

        val onlyDefinitions = physicalJavaRoot("only-definitions")
        assertEquals(onlyDefinitions, resolveMainSourceRoot(listOf(onlyDefinitions)))
        assertEquals(emptyList<File>(), guardedSources(onlyDefinitions))
        withMainSourceRootProperty(onlyDefinitions.absolutePath) {
            assertThrows(AssertionError::class.java) {
                `hardcoded Color literals stay inside the token definition files`()
            }
        }
    }

    // ── Shebang headers and default-excluded directories ─────────────────────────────────

    @Test
    fun `shebang header with multi-dollar raw quotes does not hide subsequent Color`() {
        assertEquals(listOf("ShebangProbe.kt:6"), scanText("ShebangProbe.kt", shebangProbe(SHEBANG_MULTIDOLLAR_RAW)))
    }

    @Test
    fun `shebang header with standalone triple quotes does not hide subsequent Color`() {
        assertEquals(listOf("ShebangRawProbe.kt:6"), scanText("ShebangRawProbe.kt", shebangProbe(SHEBANG_RAW)))
    }

    @Test
    fun `shebang header after UTF-8 BOM does not hide subsequent Color`() {
        val text = shebangProbe("\uFEFF$SHEBANG_MULTIDOLLAR_RAW")
        assertEquals(listOf("ShebangBomProbe.kt:6"), scanText("ShebangBomProbe.kt", text))
    }

    @Test
    fun `shebang header with unclosed template, block comment, or escaped break does not hide Color`() {
        listOf(SHEBANG_UNCLOSED_TEMPLATE, SHEBANG_BLOCK_COMMENT, SHEBANG_ESCAPED_EOL).forEach { header ->
            assertEquals(listOf("ShebangProbe.kt:6"), scanText("ShebangProbe.kt", shebangProbe(header)))
        }
    }

    @Test
    fun `shebang header ending with dollar is treated as a comment across all line endings`() {
        listOf("\n", "\r\n", "\r").forEach { eol ->
            assertEquals(
                listOf("ShebangDollar.kt:6"),
                scanText("ShebangDollar.kt", shebangProbe(SHEBANG_TRAILING_DOLLAR, eol)),
            )
            assertEquals(
                listOf("ShebangDollarComment.kt:6"),
                scanText("ShebangDollarComment.kt", shebangProbe(SHEBANG_COLOR_TRAILING_DOLLAR, eol)),
            )
            assertEquals(
                listOf("ShebangRawEol.kt:6"),
                scanText("ShebangRawEol.kt", shebangProbe(SHEBANG_RAW, eol)),
            )
        }
    }

    @Test
    fun `Color literal inside a first-line shebang header is ignored including at EOF`() {
        assertEquals(listOf("ShebangComment.kt:6"), scanText("ShebangComment.kt", shebangProbe(SHEBANG_WITH_COLOR)))
        assertEquals(emptyList<String>(), scanText("ShebangEof.kt", SHEBANG_WITH_COLOR))
        assertEquals(emptyList<String>(), scanText("ShebangBomEof.kt", "\uFEFF$SHEBANG_WITH_COLOR"))
    }

    @Test
    fun `shebang marker on a subsequent line or after leading whitespace is not a comment`() {
        assertEquals(listOf("SecondLine.kt:2"), scan("SecondLine.kt", "val a = 1", "#! $LITERAL"))
        assertEquals(listOf("Indented.kt:1"), scan("Indented.kt", " #! $LITERAL"))
        assertEquals(listOf("BlankFirst.kt:2"), scan("BlankFirst.kt", "", "#! $LITERAL"))
    }

    @Test
    fun `guardedSources scans Kotlin files inside Gradle default-excluded directories`() {
        val javaRoot = physicalJavaRoot("default-excluded-dirs")
        write("default-excluded-dirs/AstraGuardProofs/CVS/DefaultExcludedProbe.kt", SCOPE_PROBE_SOURCE)
        write("default-excluded-dirs/AstraGuardProofs/.svn/SvnProbe.kt", SCOPE_PROBE_SOURCE)
        val resolved = resolveMainSourceRoot(listOf(javaRoot))
        assertEquals(
            listOf("AstraGuardProofs/.svn/SvnProbe.kt:5", "AstraGuardProofs/CVS/DefaultExcludedProbe.kt:5"),
            hardcodedColorLocations(resolved, guardedSources(resolved)),
        )
    }

    // ── Fixtures ──────────────────────────────────────────────────────────────────────────

    private fun write(relativePath: String, text: String): File = writeScratchFile(scratch, relativePath, text)

    private fun physicalJavaRoot(name: String): File = createPhysicalJavaRoot(scratch, name)

    private fun validSourceRoot(name: String): File = createValidSourceRoot(scratch, name)

    private fun misplacedSourceRoot(name: String): File = createMisplacedSourceRoot(scratch, name)

    private fun scan(relativePath: String, vararg lines: String): List<String> =
        scanText(relativePath, lines.joinToString("\n"))

    private fun scanText(relativePath: String, text: String): List<String> =
        scanScratchText(scratch, relativePath, text)
}

private fun writeScratchFile(scratch: File, relativePath: String, text: String): File =
    scratch.resolve(relativePath).apply {
        parentFile?.mkdirs()
        writeText(text)
    }

/** A real `src/main/java` layout written with explicit relative paths (not production constants). */
private fun createPhysicalJavaRoot(scratch: File, name: String): File {
    writeScratchFile(scratch, "$name/cn/vectory/syncplayer/ui/theme/Color.kt", "val c = Color(0x01)")
    writeScratchFile(scratch, "$name/cn/vectory/syncplayer/ui/theme/Theme.kt", "val c = Color(0x01)")
    writeScratchFile(scratch, "$name/cn/vectory/syncplayer/player/AuroraPlayerUi.kt", "val c = Color(0x01)")
    return scratch.resolve(name)
}

private fun withMainSourceRootProperty(path: String, block: () -> Unit) {
    val saved = System.getProperty(MAIN_SOURCE_ROOT_PROPERTY)
    System.setProperty(MAIN_SOURCE_ROOT_PROPERTY, path)
    try {
        block()
    } finally {
        if (saved == null) System.clearProperty(MAIN_SOURCE_ROOT_PROPERTY)
        else System.setProperty(MAIN_SOURCE_ROOT_PROPERTY, saved)
    }
}

/** A source root holding the files every real one has. */
private fun createValidSourceRoot(scratch: File, name: String): File {
    ROOT_MARKER_FILES.forEach { writeScratchFile(scratch, "$name/$it", LITERAL) }
    return scratch.resolve(name)
}

/** A directory that holds `cn/vectory/syncplayer/ui/theme/Color.kt` but not `Theme.kt`. */
private fun createMisplacedSourceRoot(scratch: File, name: String): File {
    writeScratchFile(scratch, "$name/${ROOT_MARKER_FILES.first()}", LITERAL)
    return scratch.resolve(name)
}

private fun scanScratchText(scratch: File, relativePath: String, text: String): List<String> {
    scratch.resolve("scanned").deleteRecursively()
    val root = createValidSourceRoot(scratch, "scanned")
    writeScratchFile(scratch, "scanned/$relativePath", text)
    return hardcodedColorLocations(root, guardedSources(root))
}

/** System property through which `app/build.gradle.kts` hands over the absolute source root. */
internal const val MAIN_SOURCE_ROOT_PROPERTY = "cn.vectory.syncplayer.mainSourceRoot"

private const val MODULE_MAIN_SOURCE_ROOT = "src/main/java"
private const val REPOSITORY_MAIN_SOURCE_ROOT = "app/src/main/java"
private const val PACKAGE_PATH_PREFIX = "cn/vectory/syncplayer"

/** Files every real main source root holds; a candidate without them is an empty or misplaced directory. */
private val ROOT_MARKER_FILES = listOf(
    "$PACKAGE_PATH_PREFIX/ui/theme/Color.kt",
    "$PACKAGE_PATH_PREFIX/ui/theme/Theme.kt",
)

/** The only main sources allowed to spell a colour as a literal. */
internal val COLOR_DEFINITION_FILES = setOf(
    "$PACKAGE_PATH_PREFIX/ui/theme/Color.kt",
    "$PACKAGE_PATH_PREFIX/ui/theme/Theme.kt",
    "$PACKAGE_PATH_PREFIX/player/AuroraPlayerUi.kt",
)

private const val LITERAL = "Color(0xFF010203)"

@Suppress("StringShouldBeRawString")
private const val LINE_MULTIDOLLAR_EXPR = "\$\$\"Color(0x01) literal \${ text\""

@Suppress("StringShouldBeRawString")
private const val RAW_MULTIDOLLAR_EXPR = "\$\$\"\"\"Color(0x01) literal \${ text\"\"\""

@Suppress("StringShouldBeRawString")
private const val THREE_MULTIDOLLAR_EXPR =
    "\$\$\$\"\"\"\$\${ not a template | \$\$\${\"Color(0x01)\"}\"\"\""

@Suppress("StringShouldBeRawString")
private const val THRESHOLD_MULTIDOLLAR_EXPR =
    "\$\$\"exact=\$\${\"Color(0x01)\"} extra=\$\$\${\"Color(0x02)\"}\""

@Suppress("StringShouldBeRawString")
private const val ESCAPED_MULTIDOLLAR_EXPR =
    "\$\$\"quote=\\\" Color(0x01) | escaped=\\\$\${ text\""

@Suppress("StringShouldBeRawString")
private const val ESCAPED_EXTRA_MULTIDOLLAR_EXPR =
    "\$\$\"escaped=\\\$\$\${\"Color(0x01)\"}\""

@Suppress("StringShouldBeRawString")
private const val RAW_SLASH_MULTIDOLLAR_EXPR =
    "\$\$\"\"\"raw=\\\$\${\"Color(0x01)\"}\"\"\""

@Suppress("StringShouldBeRawString")
private const val NESTED_MULTIDOLLAR_EXPR =
    "\$\$\"outer \$\${\$\$\$\"\"\"inner \$\${ text | \$\$\${\"Color(0x01)\"}\"\"\"} end\""

@Suppress("StringShouldBeRawString")
private const val DEFAULT_DOLLAR_EXPR =
    "\"escaped=\\\${ text | \${\"Color(0x01)\"}\""

private fun multiDollarProbeSource(expr: String): String =
    listOf(
        "package astra.probes.sample",
        "",
        "import androidx.compose.ui.graphics.Color",
        "",
        "private val sample = $expr",
        "internal val after = Color(0xFF010203L)",
    ).joinToString("\n")

private val BOUNDARY_PROBE_SOURCE = listOf(
    "package cn.vectory.syncplayer.ui.theme",
    "",
    "import androidx.compose.ui.graphics.Color",
    "",
    "private fun 𐐀Color(x: Long) = x",
    "private fun ΩColor(x: Long) = x",
    "private fun x9Color(x: Long) = x",
    "private fun _Color(x: Long) = x",
    "internal val a = 𐐀Color(0xFF010203L)",
    "internal val b = ΩColor(0xFF010203L)",
    "internal val c = x9Color(0xFF010203L)",
    "internal val d = _Color(0xFF010203L)",
    "internal val e = androidx.compose.ui.graphics.Color(0xFF010203L)",
    "internal val f = Color(0xFF010203L)",
).joinToString("\n")

private val SCOPE_PROBE_SOURCE = listOf(
    "package cn.vectory.syncplayer.ui.theme",
    "",
    "import androidx.compose.ui.graphics.Color",
    "",
    "internal val outsideGuardRoot = Color(0xFF010203L)",
).joinToString("\n")

@Suppress("StringShouldBeRawString")
private const val SHEBANG_MULTIDOLLAR_RAW = "#!/usr/bin/env -S kotlin -Dprobe='\$\$\"\"\"'"

@Suppress("StringShouldBeRawString")
private const val SHEBANG_RAW = "#!/usr/bin/env -S kotlin -Dprobe=\"\"\""

@Suppress("StringShouldBeRawString")
private const val SHEBANG_UNCLOSED_TEMPLATE = "#!/usr/bin/env -S kotlin -Dprobe=\"\${"

private const val SHEBANG_BLOCK_COMMENT = "#!/usr/bin/env -S kotlin -Dprobe=/*"

@Suppress("StringShouldBeRawString")
private const val SHEBANG_ESCAPED_EOL = "#!/usr/bin/env -S kotlin -Dprobe=\"\\"

private const val SHEBANG_TRAILING_DOLLAR = "#!/usr/bin/env -S kotlin -Dprobe=\$"

private const val SHEBANG_COLOR_TRAILING_DOLLAR = "#!/usr/bin/env -S kotlin -Dprobe=Color(0xFF010203L) \$"

private const val SHEBANG_WITH_COLOR = "#!/usr/bin/env -S kotlin -Darg=Color(0xFF010203L)"

private fun shebangProbe(header: String, eol: String = "\n"): String =
    listOf(
        header,
        "package astra.probes.shebang",
        "",
        "import androidx.compose.ui.graphics.Color",
        "",
        "internal val shebangAfter = Color(0xFF010203L)",
    ).joinToString(eol)

/**
 * `Color(0x…)`: a call spelled `Color` whose only argument is one unbroken hexadecimal literal
 * (`0x` or `0X`, at least one digit, optional `L`/`l`, optional trailing comma). Between the parts
 * there is nothing but whitespace or a stripped comment, which leaves blanks, so a call may span
 * lines. Left-boundary filtering is done in [hardcodedColorLocations] on full Unicode code points
 * (excluding Unicode letters `L`, numbers `N`, and `_`), so `MyColor(0x…)` and `𐐀Color(0x…)` are
 * ignored while `graphics.Color(0x…)` is reported.
 *
 * Not matched, by design (text match without symbol resolution): import aliases, other argument
 * shapes (named arguments, digit underscores, `UL` suffix, decimal or binary literals, several
 * arguments as in `Color(0xFF, 0x01, 0x02)`), a call inside a template expression, and a
 * backtick-quoted name. A same-named function called this way is reported too.
 */
internal val HARDCODED_COLOR = Regex(
    """Color\s*\(\s*0[xX][0-9a-fA-F]+[lL]?\s*,?\s*\)""",
)

private val UNICODE_NUMBER_TYPES = setOf(
    Character.DECIMAL_DIGIT_NUMBER.toInt(),
    Character.LETTER_NUMBER.toInt(),
    Character.OTHER_NUMBER.toInt(),
)

private fun isBlockedLeftContext(text: String, matchStart: Int): Boolean {
    if (matchStart == 0) return false
    val cp = Character.codePointBefore(text, matchStart)
    return cp == '_'.code || Character.isLetter(cp) || Character.getType(cp) in UNICODE_NUMBER_TYPES
}

/** Every directory that may be the main source root, most trusted first. */
internal fun mainSourceRootCandidates(): List<File> = buildList {
    System.getProperty(MAIN_SOURCE_ROOT_PROPERTY)?.let { add(File(it)) }
    add(File(MODULE_MAIN_SOURCE_ROOT))
    add(File(REPOSITORY_MAIN_SOURCE_ROOT))
}

/** A directory that holds the known production files. */
internal fun isValidMainSourceRoot(root: File): Boolean =
    root.isDirectory && ROOT_MARKER_FILES.all { root.resolve(it).isFile }

/**
 * The first valid candidate. Fails (never skips) when there is none, so a missing or misplaced
 * source root cannot let the guard pass silently; the message lists every directory it tried.
 */
internal fun resolveMainSourceRoot(candidates: List<File> = mainSourceRootCandidates()): File =
    candidates.firstOrNull { isValidMainSourceRoot(it) }
        ?: throw AssertionError("no valid main source root; tried: ${candidates.joinToString { it.absolutePath }}")

/** Every Kotlin file under [sourceRoot] except the three colour definition files. */
internal fun guardedSources(sourceRoot: File): List<File> =
    sourceRoot.walkTopDown()
        .filter { it.isFile && it.extension == "kt" }
        .filterNot { it.relativeTo(sourceRoot).invariantSeparatorsPath in COLOR_DEFINITION_FILES }
        .sortedBy { it.invariantSeparatorsPath }
        .toList()

/**
 * `path:line` of every `Color(0x…)` in [sources], path relative to [sourceRoot]. The line is the
 * one `Color` is written on, so a literal that spans several lines is reported at its start.
 */
internal fun hardcodedColorLocations(sourceRoot: File, sources: List<File>): List<String> =
    sources
        .flatMap { source ->
            val text = stripCommentsAndStrings(source.readText())
            val path = source.relativeTo(sourceRoot).invariantSeparatorsPath
            HARDCODED_COLOR.findAll(text)
                .filterNot { isBlockedLeftContext(text, it.range.first) }
                .map { "$path:${lineOf(text, it.range.first)}" }
                .toList()
        }
        .sorted()

/** The 1-based number of the line that holds the character at [offset]; recognizes LF, CRLF, and bare CR. */
internal fun lineOf(text: String, offset: Int): Int {
    var line = 1
    val limit = offset.coerceAtMost(text.length)
    for (i in 0 until limit) {
        val ch = text[i]
        if (ch == '\n' || (ch == '\r' && text.getOrNull(i + 1) != '\n')) line++
    }
    return line
}

/**
 * [text] with comments and the interior of string and character literals replaced by spaces.
 * Outer quotes, apostrophes, and line breaks (`\n`, `\r\n`, `\r`) stay in place so every offset
 * keeps its original line number.
 *
 * Handled constructs:
 * - Optional first-line shebang (`#!` at index 0 or right after a UTF-8 BOM, to LF, CRLF, or bare CR).
 * - Line comments (`//` to LF, CRLF, or bare CR) and nested block/KDoc comments (`/* … */`).
 * - Single-line strings (`"…"`) and raw strings (`"""…"""`), with or without a leading `$`
 *   interpolation prefix. In a single-line string a backslash takes the next character with it,
 *   a line break included; a raw string has no escapes and closes on the last three quotes of a
 *   run of three or more consecutive quotes.
 * - Character literals (`'…'`, including escapes such as `'"'`, `'\\'`, `'\uXXXX'`).
 * - Template expressions inside single-line and raw strings: each string's interpolation threshold
 *   `n` is the length of its leading `$` prefix (defaulting to 1). A run of at least `n`
 *   consecutive unescaped `$` characters followed immediately by `{` opens an expression with the
 *   last `n` dollars; braces are balanced while nested strings (each with its own threshold),
 *   character literals, and comments inside the expression are skipped; the enclosing string is
 *   blanked to its outer quotes, template included.
 *
 * Known limitations (a lightweight text scanner, not a Kotlin lexer):
 * - Backtick-quoted identifiers (e.g. `` `a"b` ``) are not recognized, and quotes inside them
 *   can mask subsequent code.
 * - A `Color(0x…)` call written directly inside a template expression is blanked with its string.
 */
internal fun stripCommentsAndStrings(text: String): String {
    val out = text.toCharArray()
    var i = 0
    val shebangStart = if (text.startsWith('\uFEFF')) 1 else 0
    if (text.startsWith("#!", shebangStart)) {
        i = blank(out, shebangStart, endOfLineComment(text, shebangStart))
    }
    while (i < text.length) {
        i = when {
            text.startsWith("//", i) -> blank(out, i, endOfLineComment(text, i))
            text.startsWith("/*", i) -> blank(out, i, endOfBlockComment(text, i))
            text[i] == '"' || text[i] == '$' -> scanStringOrAdvance(text, out, i)
            text[i] == '\'' -> blankCharLiteral(text, out, i)
            else -> i + 1
        }
    }
    return String(out)
}

private fun isLineBreak(ch: Char): Boolean = ch == '\n' || ch == '\r'

/** Blanks [from, until) of [out], line breaks excepted, and returns [until]. */
private fun blank(out: CharArray, from: Int, until: Int): Int {
    for (i in from until until) {
        if (!isLineBreak(out[i])) out[i] = ' '
    }
    return until
}

/** Index of the line break (`\n` or `\r`), or end of [text], ending the line comment or shebang at [start]. */
private fun endOfLineComment(text: String, start: Int): Int {
    var i = start + 2
    while (i < text.length && !isLineBreak(text[i])) i++
    return i
}

/** Index just past the block comment opening at [start]; block comments nest. */
private fun endOfBlockComment(text: String, start: Int): Int {
    var depth = 1
    var i = start + 2
    while (i < text.length) {
        when {
            text.startsWith("/*", i) -> {
                depth++
                i++
            }
            text.startsWith("*/", i) -> {
                depth--
                if (depth == 0) return i + 2
                i++
            }
        }
        i++
    }
    return text.length
}

/**
 * Consumes a run of consecutive unescaped `$` starting at [start]. When at least [threshold]
 * dollars are immediately followed by `{`, the last [threshold] dollars open a template expression
 * at `{`; otherwise the whole run stays literal text.
 */
private fun advanceAfterDollarRun(text: String, start: Int, threshold: Int): Int {
    var end = start + 1
    while (end < text.length && text[end] == '$') end++
    return if (end - start >= threshold && text.getOrNull(end) == '{') {
        endOfTemplateExpression(text, openBrace = end)
    } else {
        end
    }
}

/** Index of the closing quote, unescaped line break, or end of [text] for the one-line string at [start]. */
private fun lineStringTerminator(text: String, start: Int, interpolationThreshold: Int): Int {
    var i = start + 1
    while (i < text.length && text[i] != '"' && !isLineBreak(text[i])) {
        i = when (text[i]) {
            '\\' -> i + if (text.startsWith("\r\n", i + 1)) 3 else 2
            '$' -> advanceAfterDollarRun(text, i, interpolationThreshold)
            else -> i + 1
        }
    }
    return i.coerceAtMost(text.length)
}

/**
 * Index of the closing `"""`, or of the end of [text], for the raw string opening at [start].
 * A raw string has no backslash escapes; in a run of three or more consecutive quotes, the last
 * three close the string and any earlier quotes remain part of its content.
 */
private fun rawStringTerminator(text: String, start: Int, interpolationThreshold: Int): Int {
    var i = start + 3
    while (i < text.length) {
        when {
            text.startsWith("\"\"\"", i) -> {
                var end = i + 3
                while (end < text.length && text[end] == '"') end++
                return end - 3
            }
            text[i] == '$' -> i = advanceAfterDollarRun(text, i, interpolationThreshold)
            else -> i++
        }
    }
    return text.length
}

/**
 * Index just past the `}` matching the `{` opening at [openBrace], or the end of [text] if unclosed.
 * Tracks nested `{}` while skipping nested strings (each with its own dollar prefix threshold),
 * character literals, and comments.
 */
private fun endOfTemplateExpression(text: String, openBrace: Int): Int {
    var depth = 1
    var i = openBrace + 1
    while (i < text.length && depth > 0) {
        i = when {
            text.startsWith("//", i) -> endOfLineComment(text, i)
            text.startsWith("/*", i) -> endOfBlockComment(text, i)
            text[i] == '"' || text[i] == '$' -> scanStringOrAdvance(text, out = null, start = i)
            text[i] == '\'' -> endOfCharLiteral(text, i)
            text[i] == '{' -> {
                depth++
                i + 1
            }
            text[i] == '}' -> {
                depth--
                i + 1
            }
            else -> i + 1
        }
    }
    return i
}

/**
 * Scans a string literal starting at [start] (with an optional leading `$` prefix whose length
 * sets the interpolation threshold, defaulting to 1), blanking its interior into [out] when
 * non-null. Leading `$` characters not followed by `"` are left intact and skipped.
 */
private fun scanStringOrAdvance(text: String, out: CharArray?, start: Int): Int {
    var quoteStart = start
    while (quoteStart < text.length && text[quoteStart] == '$') quoteStart++
    if (text.getOrNull(quoteStart) != '"') return quoteStart
    val threshold = (quoteStart - start).coerceAtLeast(1)
    return blankString(text, out, quoteStart, threshold)
}

/**
 * Blanks the inside of the string whose opening quote is at [start] into [out] (if non-null),
 * outer quotes kept, and returns the index just past it.
 */
private fun blankString(text: String, out: CharArray?, start: Int, interpolationThreshold: Int): Int {
    val quotes = if (text.startsWith("\"\"\"", start)) 3 else 1
    val terminator = if (quotes == 3) {
        rawStringTerminator(text, start, interpolationThreshold)
    } else {
        lineStringTerminator(text, start, interpolationThreshold)
    }
    if (out != null) blank(out, start + quotes, terminator)
    return if (text.startsWith("\"".repeat(quotes), terminator)) terminator + quotes else terminator
}

/** Index just past the character literal at [start], or `start + 1` if it does not open a closed literal. */
private fun endOfCharLiteral(text: String, start: Int): Int {
    val body = start + 1
    val past = when (text.getOrNull(body)) {
        '\\' -> body + 2 + if (text.getOrNull(body + 1) == 'u') 4 else 0
        null, '\r', '\n' -> return start + 1
        else -> body + 1
    }
    return if (text.getOrNull(past) == '\'') past + 1 else start + 1
}

/**
 * Blanks the inside of the character literal opening at [start], apostrophes kept, and returns
 * the index to go on from. An apostrophe that does not open one is left as it is.
 */
private fun blankCharLiteral(text: String, out: CharArray, start: Int): Int {
    val end = endOfCharLiteral(text, start)
    if (end > start + 1) blank(out, start + 1, end - 1)
    return end
}
