package io.github.koollsl.lsl.references

import io.github.koollsl.lsl.definitions.LslDefinitionData
import com.intellij.openapi.components.service
import com.intellij.openapi.util.TextRange
import com.intellij.psi.*
import com.intellij.psi.impl.source.resolve.ResolveCache
import com.intellij.util.IncorrectOperationException
import io.github.koollsl.lsl.inspections.LslInspectionSymbolCache
import io.github.koollsl.lsl.preprocessor.LslPreprocessorEngine
import io.github.koollsl.lsl.psi.LslElementFactory
import io.github.koollsl.lsl.psi.LslExpressionFunctionCall
import io.github.koollsl.lsl.psi.LslFile
import io.github.koollsl.lsl.psi.LslFunction

class LslExpressionFunctionCallReference(val element: LslExpressionFunctionCall) :
    PsiReferenceBase<PsiElement>(element), PsiPolyVariantReference {

    private val engine: LslPreprocessorEngine =
        element.project.service<LslPreprocessorEngine>()

    override fun resolve(): PsiElement? {
        if (engine.isElementDisabled(element)) {
            return multiResolve(false).firstOrNull()?.element
        }

        val containingFile = element.containingFile as? LslFile
        if (containingFile != null && containingFile.virtualFile?.extension.equals("lslp", ignoreCase = true)) {
            // Search the current file first; only consult the root-context include cache on a miss.
            // If stale, that cache rebuilds from this root's definitions and current included files.
            val functionInThisFile = findFunctionInThisFile(containingFile, element.functionName)
            if (functionInThisFile != null) return functionInThisFile
        }

        val results = multiResolve(false).mapNotNull { it.element }
        val rootFile = containingFile ?: return results.firstOrNull()
        if (!rootFile.virtualFile?.extension.equals("lslp", ignoreCase = true)) {
            return results.firstOrNull()
        }

        val functionName = element.functionName ?: return null
        val contextualFunction = findFunctionInIncludedFiles(rootFile, functionName)
        if (contextualFunction != null) return contextualFunction

        return LslDefinitionData.getInstance(element.project).functions[functionName]
    }

    override fun multiResolve(incompleteCode: Boolean): Array<ResolveResult> {
        // Early return for disabled elements to bypass resolve cache overhead
        if (engine.isElementDisabled(element)) {
            return arrayOf(PsiElementResolveResult(element))
        }

        return ResolveCache.getInstance(element.project).resolveWithCaching(
            this,
            { referenceBase, _ -> referenceBase.collectResolutionCandidates() },
            false,
            incompleteCode,
        )
    }

    override fun getRangeInElement(): TextRange =
        element.functionNameIdentifier?.textRangeInParent ?: TextRange.EMPTY_RANGE

    override fun handleElementRename(newElementName: String): PsiElement {
        val identifier = element.functionNameIdentifier
            ?: throw IncorrectOperationException("LslExpressionFunctionCall has no function name identifier")
        return identifier.replace(LslElementFactory.createIdentifier(element.project, newElementName))
    }

    private fun collectResolutionCandidates(): Array<ResolveResult> {
        // Double-check disablement inside cached resolve execution
        if (engine.isElementDisabled(element)) {
            return arrayOf(PsiElementResolveResult(element))
        }

        val functionName = element.functionName ?: return emptyArray()
        val project = element.project
        val containingFile = element.containingFile as? LslFile ?: return emptyArray()
        val usesRootContext = containingFile.virtualFile?.extension.equals("lslp", ignoreCase = true)
        val contextualFunctions = if (usesRootContext) {
            project.service<LslInspectionSymbolCache>()
                .getActiveIncludedFunctions(containingFile)
                .filter { it.name == functionName }
        } else {
            emptyList()
        }

        // 1. Local functions (from cached file symbols)
        val localFunctions = LslFileSymbolCache.getSymbols(containingFile)
            .functions
            .filter { it.name == functionName }

        // 2. Included files
        val includedFiles = LslFileSymbolCache.getSymbols(containingFile).includedFiles
        val includedFunctions = includedFiles.flatMap { file ->
            LslFileSymbolCache.getSymbols(file)
                .functions
                .filter { it.name == functionName }
        }

        // 3. Built‑in functions
        val builtinFunctions = listOfNotNull(
            LslDefinitionData.getInstance(project).functions[functionName]
        )

        return (contextualFunctions + localFunctions + includedFunctions + builtinFunctions)
            .distinct()
            .map { PsiElementResolveResult(it) }
            .toTypedArray()
    }

    // This lookup uses only the current file's cached symbols, avoiding include traversal.
    private fun findFunctionInThisFile(file: LslFile, name: String?): LslFunction? {
        if (name == null) return null
        return LslFileSymbolCache.getSymbolsInThisFile(file)
            .functions
            .firstOrNull { it.name == name }
    }

    // Active declarations are selected under this root's definitions and map back to source PSI.
    private fun findFunctionInIncludedFiles(file: LslFile, name: String): LslFunction? =
        file.project.service<LslInspectionSymbolCache>()
            .getActiveIncludedFunctions(file)
            .firstOrNull { it.name == name }
}