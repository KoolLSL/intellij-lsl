package io.github.koollsl.lsl.preprocessor

import com.intellij.openapi.components.Service
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectRootManager
import com.intellij.openapi.util.Key
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.*
import com.intellij.psi.util.*
import io.github.koollsl.lsl.psi.*
import io.github.koollsl.lsl.utils.getPathKey
import java.io.File
import kotlin.collections.ArrayDeque
import kotlin.collections.last

private class ProcessedSourceProvider(
    private val engine: LslPreprocessorEngine,
    private val file: PsiFile,
    private val project: Project
) : CachedValueProvider<LslPreprocessorEngine.ProcessedSource> {
    // Recompute directive expansion when the source file or project roots change.
    override fun compute(): CachedValueProvider.Result<LslPreprocessorEngine.ProcessedSource> {
        val result = engine.processDirectives(
            LslPreprocessorEngine.SourceContext(file = file, project = project),
            false
        )
        return CachedValueProvider.Result.create(
            result,
            file,
            ProjectRootManager.getInstance(project)
        )
    }
}


@Service(Service.Level.PROJECT)
class LslPreprocessorEngine(private val project: Project) {

    private val outputGenerator by lazy { LslOutputGenerator(project, this) }

    private val MAX_INCLUDE_DEPTH = 30
    private val DIRECTIVE_REGEX = Regex("""^\s*#\s*([a-zA-Z_]\w*)(?:\s+(.*)|$)""")

    // Unique key to store the cached result on the PsiFile
    private val PROCESSED_SOURCE_KEY =
        Key.create<CachedValue<ProcessedSource>>("PROCESSED_SOURCE")

    private data class BlockState(
        val parentActive: Boolean,
        var conditionMet: Boolean,
        var currentBranchActive: Boolean,
        val lineStart: Int // Track line number where block opened
    )

    /**
     * Input configuration and state tracking passed down the preprocessor execution tree.
     */
    data class SourceContext(
        val file: PsiFile?,
        val project: Project,
        val definitions: Map<String, String> = emptyMap(),
        val visitedFiles: MutableSet<String> = mutableSetOf(),
        val depth: Int = 0,
        val includeCounter: Int = 0,
        val includeFilesById: MutableMap<Int, PsiFile> = mutableMapOf()
    ) {
        /**
         * Prepares a child context when stepping into an included file.
         * Increments recursion depth and tracks visited paths to prevent infinite recursion loops.
         */
        fun forChild(
            targetFile: PsiFile,
            targetPath: String,
            inheritedDefinitions: Map<String, String> = definitions
        ): SourceContext {
            visitedFiles.add(targetPath) // Modifies the shared set instance
            return copy(
                file = targetFile,
                definitions = inheritedDefinitions,
                depth = depth + 1,
                includeCounter = includeCounter + 1
            )
        }
    }

    /**
     * Output data produced by preprocessing execution.
     */
    data class ProcessedSource(
        val expandedText: String,
        val definitions: Map<String, String> = emptyMap(),
        val disabledLineNumbers: List<Int> = emptyList(),
        val diagnostics: List<SourceDiagnostic> = emptyList(),
        val includedFiles: List<PsiFile> = emptyList(),
        val processedIncludeCount: Int = 0,
        val includeFilesById: Map<Int, PsiFile> = emptyMap()
    )

    /**
     * Structural anomaly or syntax issue detected during preprocessing.
     */
    sealed interface SourceDiagnostic {
        val lineNumber: Int

        data class UnmatchedElseOrEndif(
            override val lineNumber: Int,
            val directive: String
        ) : SourceDiagnostic

        data class UnclosedBlockAtEof(
            override val lineNumber: Int,
            val directive: String
        ) : SourceDiagnostic

        data class UnknownDirective(
            override val lineNumber: Int,
            val directive: String
        ) : SourceDiagnostic

        data class IncludeFailed(
            override val lineNumber: Int,
            val path: String
        ) : SourceDiagnostic
    }
    // Resolve this VFS entry to its PSI representation.
    private fun VirtualFile.toPsi(): PsiFile? =
        PsiManager.getInstance(project).findFile(this)

    // Return the VFS entry backing this PSI file, when available.
    private fun PsiFile.toVf(): VirtualFile? =
        this.virtualFile

//    fun getCachedProcessDirectives(ctx: PreprocessorContext): PreprocessorContext {
//        val file = ctx.file ?: return ctx
//        if (!file.isValid) return ctx
//
//        return CachedValuesManager.getCachedValue(file, PREPROCESSOR_STATE_KEY) {
//            // Do a fresh directives retrieval on the context
//            processDirectives(ctx)
//
//            // Cache invalidates when PSI modifications occur anywhere in the project
//            // (critical for cross-file #include updates)
//            CachedValueProvider.Result.create(
//                ctx,
//                PsiModificationTracker.MODIFICATION_COUNT
//            )
//        }
//    }
    // Cache root calls only; child contexts depend on traversal state that is not cache-safe.
    fun getCachedProcessDirectives(ctx: SourceContext): ProcessedSource {
        val file = ctx.file ?: return ProcessedSource(expandedText = "")

        if (ctx.definitions.isNotEmpty() || ctx.visitedFiles.isNotEmpty() || ctx.depth != 0 || ctx.includeCounter != 0) {
            return processDirectives(ctx, false)
        }

        return CachedValuesManager.getManager(ctx.project).getCachedValue(
            file,
            PROCESSED_SOURCE_KEY,
            ProcessedSourceProvider(this, file, ctx.project),
            false // trackValue = false (standard for AST/PSI dependencies)
        )
    }


    /**
     * Processes preprocessor directives for a given source context.
     *
     * Workflow Overview:
     * 1. Validation & Setup: Guard against null files, invalid PSI, disposed projects, or maximum include recursion depth.
     * 2. Identity Tracking: Collect file identifiers (paths) to prevent recursive self-inclusion loops.
     * 3. Line-by-Line Lexing: Parse directives (#if, #ifdef, #define, #include, etc.) using a branch evaluation stack.
     * 4. Content Aggregation: Collect enabled source lines into [StringBuilder], track disabled line numbers for highlighting,
     *    and append diagnostics for unmatched/unclosed directives or missing include files.
     * 5. Recursive Includes: When a valid `#include` is encountered in an active branch, recurse into the target file via
     *    [SourceContext.forChild] and merge its produced text, definitions, and diagnostics into the parent result.
     * 6. EOF Validation: Report unclosed `#if` blocks remaining on the stack at the end of the file.
     *
     * @param ctx Immutable input configuration and state tracking.
     * @param markIncludes Whether to add markers used to preserve include-section boundaries.
     * @return Fully aggregated [ProcessedSource] result.
     */
    fun processDirectives(ctx: SourceContext, markIncludes: Boolean): ProcessedSource {
        val file = ctx.file ?: return ProcessedSource(expandedText = "")
        val project = ctx.project

        // Guard clause: enforce safety limits against excessive depth, invalid PSI, or cancelled project scopes
        if (ctx.depth > MAX_INCLUDE_DEPTH || !file.isValid || project.isDisposed) {
            return ProcessedSource(expandedText = "")
        }

        val text = file.text

        // Output accumulators
        val expandedTextBuilder = StringBuilder()
        val localDefinitions = ctx.definitions.toMutableMap()
        val disabledLineNumbers = mutableListOf<Int>()
        val diagnostics = mutableListOf<SourceDiagnostic>()
        var totalIncludesProcessed = ctx.includeCounter

        // Conditional branch evaluation stack tracking active/inactive preprocessor regions
        val stack = ArrayDeque<BlockState>()

        for ((index, line) in text.lineSequence().withIndex()) {
            val lineNumber = index + 1 // 1-based index for diagnostics and IDE line highlighting
            val trimmed = line.trim()
            val match = DIRECTIVE_REGEX.find(trimmed)

            if (match != null) {
                val directive = match.groupValues.getOrNull(1)?.lowercase() ?: continue
                val rawArgs = match.groupValues.getOrNull(2) ?: ""
                val args = LslDirectiveEvaluator.stripTrailingComment(rawArgs).trim()

                when (directive) {
                    "ifdef" -> {
                        val parentActive = isCurrentlyActive(stack)
                        val ident = args.split(Regex("""\s+""")).firstOrNull()?.trim() ?: ""
                        val cond = parentActive && ident.isNotEmpty() && localDefinitions.containsKey(ident)
                        stack.addLast(BlockState(parentActive, cond, cond, lineNumber))
                    }

                    "ifndef" -> {
                        val parentActive = isCurrentlyActive(stack)
                        val ident = args.split(Regex("""\s+""")).firstOrNull()?.trim() ?: ""
                        val cond = parentActive && (ident.isEmpty() || !localDefinitions.containsKey(ident))
                        stack.addLast(BlockState(parentActive, cond, cond, lineNumber))
                    }

                    "if" -> {
                        val parentActive = isCurrentlyActive(stack)
                        val cond = parentActive && evaluateCondition(args, localDefinitions)
                        stack.addLast(BlockState(parentActive, cond, cond, lineNumber))
                    }

                    "elif" -> {
                        if (stack.isEmpty()) {
                            diagnostics.add(SourceDiagnostic.UnmatchedElseOrEndif(lineNumber, directive))
                        } else {
                            val top = stack.last()
                            val cond =
                                top.parentActive && !top.conditionMet && evaluateCondition(args, localDefinitions)
                            top.currentBranchActive = cond
                            if (cond) top.conditionMet = true
                        }
                    }

                    "else" -> {
                        if (stack.isEmpty()) {
                            diagnostics.add(SourceDiagnostic.UnmatchedElseOrEndif(lineNumber, directive))
                        } else {
                            val top = stack.last()
                            val cond = top.parentActive && !top.conditionMet
                            top.currentBranchActive = cond
                            top.conditionMet = true
                        }
                    }

                    "endif" -> {
                        if (stack.isEmpty()) {
                            diagnostics.add(SourceDiagnostic.UnmatchedElseOrEndif(lineNumber, directive))
                        } else {
                            stack.removeLast()
                        }
                    }

                    "define" -> {
                        if (isCurrentlyActive(stack)) {
                            LslDirectiveEvaluator.parseAndAddDefine(args, localDefinitions)
                        }
                    }

                    "undef" -> {
                        if (isCurrentlyActive(stack)) {
                            val ident = args.split(Regex("""\s+""")).firstOrNull()?.trim() ?: ""
                            if (ident.isNotEmpty()) {
                                localDefinitions.remove(ident)
                            }
                        }
                    }

                    "inline" -> {
                        if (isCurrentlyActive(stack)) {
                            // Preserve any code preceding the #inline directive on the same line
                            val prefixCode = line.substring(0, match.range.first)
                            if (prefixCode.trim().isNotEmpty()) {
                                expandedTextBuilder.appendLine(prefixCode)
                            }
                            // Emit a synthetic marker comment so performInlining can pick it up
                            expandedTextBuilder.appendLine("// __LSL_INLINE__")
                            expandedTextBuilder.appendLine(rawArgs.trimEnd())
                        } else {
                            disabledLineNumbers.add(lineNumber)
                        }
                    }

                    "include" -> {
                        if (isCurrentlyActive(stack)) {
                            val includedPath = args.trim().trim('"', '<', '>')
                            if (includedPath.isNotEmpty()) {
                                val collector = LslIncludesCollector.getInstance(project)
                                val includedPsi = collector.resolveIncludeFile(includedPath, file)

                                if (includedPsi != null && includedPsi.isValid) {
                                    val pathKey = includedPsi.getPathKey()

                                    //LslDebug.log("pathKey $pathKey")
                                    // Check against local visited set (seeded from ctx.visitedFiles)
                                    if (pathKey !in ctx.visitedFiles) {
                                        ctx.visitedFiles.add(pathKey)

                                        // Child processing copies this active macro state before changing it.
                                        val childCtx = ctx.forChild(
                                            includedPsi,
                                            pathKey,
                                            localDefinitions
                                        )

                                        // Recursive execution returning child result
                                        val childResult = processDirectives(childCtx, markIncludes)

                                        // Wrap child result with include markers for emitSection parsing
                                        if (markIncludes) {
                                            val id = ctx.includeFilesById.size + 1
                                            ctx.includeFilesById[id] = includedPsi
                                            val incName = includedPsi.name
                                            expandedTextBuilder.appendLine("// __LSL_INC_START__:$id:$incName")
                                            if (childResult.expandedText.isNotEmpty()) {
                                                expandedTextBuilder.append(childResult.expandedText)
                                                if (!childResult.expandedText.endsWith("\n")) {
                                                    expandedTextBuilder.appendLine()
                                                }
                                            }
                                            expandedTextBuilder.appendLine("// __LSL_INC_END__:$id:$incName")
                                        } else {
                                            expandedTextBuilder.append(childResult.expandedText)
                                        }

                                        // Merge child outputs into parent execution state
                                        localDefinitions.clear()
                                        localDefinitions.putAll(childResult.definitions)
                                        diagnostics.addAll(childResult.diagnostics)
                                        totalIncludesProcessed += childResult.processedIncludeCount + 1

                                        //LslDebug.log("#include RESOLVED: $includedPsi.name")
                                    } else {
                                        //LslDebug.log("#include SKIP (already inlined in dependency branch): $pathKey")
                                    }
                                } else {
                                    diagnostics.add(SourceDiagnostic.IncludeFailed(lineNumber, includedPath))
                                }
                            }
                        } else {
                            disabledLineNumbers.add(lineNumber)
                        }
                    }

                    else -> {
                        if (isCurrentlyActive(stack)) {
                            // Unrecognized directive starting with '#' in an active code section
                            diagnostics.add(SourceDiagnostic.UnknownDirective(lineNumber, directive))
                        } else {
                            disabledLineNumbers.add(lineNumber)
                        }
                    }
                }
            } else {
                // Standard source line (no preprocessor directive detected)
                if (isCurrentlyActive(stack)) {
                    expandedTextBuilder.appendLine(line)
                } else {
                    disabledLineNumbers.add(lineNumber)
                }
            }
        }

        // EOF Diagnostic Check: Detect unclosed #if / #ifdef / #ifndef blocks
        while (stack.isNotEmpty()) {
            val unclosed = stack.removeLast()
            diagnostics.add(
                SourceDiagnostic.UnclosedBlockAtEof(
                    lineNumber = unclosed.lineStart,
                    directive = "unclosed preprocessor block"
                )
            )
        }

        return ProcessedSource(
            expandedText = expandedTextBuilder.toString(),
            definitions = localDefinitions,
            disabledLineNumbers = disabledLineNumbers,
            diagnostics = diagnostics,
            processedIncludeCount = totalIncludesProcessed,
            includeFilesById = ctx.includeFilesById
        )
    }

    // Check whether an element's source offset lies in a disabled preprocessor region.
    fun isElementDisabled(element: PsiElement): Boolean {
        val file = element.containingFile ?: return false
        val disabledRanges = getDisabledRanges(file)
        if (disabledRanges.isEmpty()) return false

        return try {
            disabledRanges.any { it.containsOffset(element.textOffset) }
        } catch (_: Exception) {
            false
        }
    }

    // Cache the source ranges disabled by conditional directives.
    fun getDisabledRanges(file: PsiFile): List<TextRange> {
        if (!file.isValid) return emptyList()

        return CachedValuesManager.getCachedValue(file) {
            val ranges = computeDisabledRanges(file)
            CachedValueProvider.Result.create(ranges, file)
        }
    }


    /**
     * Checks if a specific TextRange is fully contained within any disabled preprocessor range in the file.
     * Efficiently uses the cached getDisabledRanges list.
     */
    fun isDisabledText(file: PsiFile, range: TextRange): Boolean {
        if (range.isEmpty) return false
        val disabledRanges = getDisabledRanges(file)
        if (disabledRanges.isEmpty()) return false
        return disabledRanges.any { disabled -> disabled.contains(range) }
    }

    // Normalize directive syntax, then evaluate its expression against active definitions.
    fun evaluateCondition(expression: String, definitions: Map<String, String>): Boolean {
        var trimmed = expression.trim()
        if (trimmed.isEmpty()) return false
        if (trimmed.startsWith("#")) {
            trimmed = trimmed.removePrefix("#").trim()
        }
        if (trimmed.startsWith("if", ignoreCase = true) && (trimmed.length == 2 || trimmed[2].isWhitespace() || trimmed[2] == '(' || trimmed[2] == '!')) {
            trimmed = trimmed.substring(2).trim()
        } else if (trimmed.startsWith("elif", ignoreCase = true) && (trimmed.length == 4 || trimmed[4].isWhitespace() || trimmed[4] == '(' || trimmed[4] == '!')) {
            trimmed = trimmed.substring(4).trim()
        } else if (trimmed.startsWith("ifdef", ignoreCase = true) && (trimmed.length == 5 || trimmed[5].isWhitespace() || trimmed[5] == '(')) {
            val ident = trimmed.substring(5).trim().removeSurrounding("(", ")").trim()
            return definitions.containsKey(ident)
        } else if (trimmed.startsWith("ifndef", ignoreCase = true) && (trimmed.length == 6 || trimmed[6].isWhitespace() || trimmed[6] == '(')) {
            val ident = trimmed.substring(6).trim().removeSurrounding("(", ")").trim()
            return !definitions.containsKey(ident)
        }
        if (trimmed.isEmpty()) return false
        val tokens = LslDirectiveEvaluator.tokenize(trimmed)
        if (tokens.isEmpty()) return false
        val parser = LslDirectiveEvaluator.ExpressionParser(tokens, definitions)
        return runCatching { parser.parse() }.getOrDefault(false)
    }

    // Output generation is delegated so directive-state APIs remain focused on editor features.
    fun getModuleAndRoots(file: PsiFile, project: Project): List<VirtualFile> =
        outputGenerator.getModuleAndRoots(file, project)

    fun processLslpFile(virtualFile: VirtualFile, project: Project): VirtualFile? =
        outputGenerator.processLslpFile(virtualFile, project)

    fun purgeNonBuildFiles(buildDir: File, parentVirtualDir: VirtualFile? = null) =
        outputGenerator.purgeNonBuildFiles(buildDir, parentVirtualDir)

    fun purgeNonBuildVirtualFiles(parentVirtualDir: VirtualFile) =
        outputGenerator.purgeNonBuildVirtualFiles(parentVirtualDir)

    fun processFilesOnSave(virtualFiles: Collection<VirtualFile>) =
        outputGenerator.processFilesOnSave(virtualFiles)

    internal fun getFilesToProcessOnSave(virtualFiles: Collection<VirtualFile>): LinkedHashSet<VirtualFile> =
        outputGenerator.getFilesToProcessOnSave(virtualFiles)

    fun processFileOnSave(virtualFile: VirtualFile): VirtualFile? =
        outputGenerator.processFileOnSave(virtualFile)

    fun preprocessFile(
        file: PsiFile,
        initialDefinitions: Map<String, String> = emptyMap(),
        generatedFileName: String = "${file.name.substringBeforeLast('.')}.lsl"
    ): String = outputGenerator.preprocessFile(file, initialDefinitions, generatedFileName)

    // Map disabled source line numbers from directive processing to document offsets.
    fun computeDisabledRanges(file: PsiFile?): List<TextRange> {
        if (file == null || !file.isValid || file.project.isDisposed) return emptyList()

        val document = PsiDocumentManager.getInstance(file.project).getDocument(file) ?: return emptyList()

        val sourceCtx = SourceContext(
            file = file,
            project = file.project
        )

        val processed = getCachedProcessDirectives(sourceCtx)

        val rawDisabledRanges = processed.disabledLineNumbers.mapNotNull { lineNumber ->
            val lineIndex = lineNumber - 1
            if (lineIndex in 0 until document.lineCount) {
                val start = document.getLineStartOffset(lineIndex)
                val end = document.getLineEndOffset(lineIndex)
                if (end > start) TextRange(start, end) else null
            } else null
        }

        return mergeContiguousRanges(rawDisabledRanges)
    }

    data class InliningResult(
        val transformedCode: String,
        val inlinedGlobals: Set<String>,
        val inlinedFunctions: Set<String>
    )

    sealed class ConstantValue {
        data class IntVal(val value: Int) : ConstantValue() {
            override fun toLiteralString(): String = value.toString()
        }

        data class FloatVal(val value: Float) : ConstantValue() {
            override fun toLiteralString(): String {
                val normalized = if (value == 0.0f) 0.0f else value
                val s = normalized.toString()
                return if (s.contains('.') || s.contains('e') || s.contains('E')) s else "$s.0"
            }
        }

        data class StrVal(val value: String) : ConstantValue() {
            override fun toLiteralString(): String {
                val escaped = value
                    .replace("\\", "\\\\")
                    .replace("\"", "\\\"")
                    .replace("\n", "\\n")
                    .replace("\t", "\\t")
                return "\"$escaped\""
            }
        }

        data class VectorVal(val x: ConstantValue, val y: ConstantValue, val z: ConstantValue) : ConstantValue() {
            override fun toLiteralString(): String =
                "<${x.toLiteralString()}, ${y.toLiteralString()}, ${z.toLiteralString()}>"
        }

        data class RotationVal(val x: ConstantValue, val y: ConstantValue, val z: ConstantValue, val s: ConstantValue) :
            ConstantValue() {
            override fun toLiteralString(): String =
                "<${x.toLiteralString()}, ${y.toLiteralString()}, ${z.toLiteralString()}, ${s.toLiteralString()}>"
        }

        data class ListVal(val elements: List<ConstantValue>) : ConstantValue() {
            override fun toLiteralString(): String =
                "[${elements.joinToString(", ") { it.toLiteralString() }}]"
        }

        abstract fun toLiteralString(): String
    }

    fun evaluateConstantExpression(
        expr: PsiElement?,
        resolvedConstants: Map<String, ConstantValue> = emptyMap()
    ): ConstantValue? = outputGenerator.evaluateConstantExpression(expr, resolvedConstants)

    fun identifyConstantVariables(psiFile: PsiFile): Map<String, ConstantValue> =
        outputGenerator.identifyConstantVariables(psiFile)

    fun performInlining(code: String, project: Project): InliningResult =
        outputGenerator.performInlining(code, project)

    // The top conditional frame determines whether the current source branch is active.
    private fun isCurrentlyActive(stack: ArrayDeque<BlockState>): Boolean {
        return stack.isEmpty() || stack.last().currentBranchActive
    }

    // Coalesce nearby disabled line ranges to simplify editor highlighting.
    private fun mergeContiguousRanges(ranges: List<TextRange>): List<TextRange> {
        if (ranges.isEmpty()) return emptyList()
        val sorted = ranges.sortedBy { it.startOffset }
        val merged = mutableListOf<TextRange>()
        var currentStart = sorted[0].startOffset
        var currentEnd = sorted[0].endOffset

        for (i in 1 until sorted.size) {
            val r = sorted[i]
            if (r.startOffset <= currentEnd + 2) {
                currentEnd = maxOf(currentEnd, r.endOffset)
            } else {
                merged.add(TextRange(currentStart, currentEnd))
                currentStart = r.startOffset
                currentEnd = r.endOffset
            }
        }
        merged.add(TextRange(currentStart, currentEnd))
        return merged
    }


}