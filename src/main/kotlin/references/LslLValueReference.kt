package io.github.koollsl.lsl.references

import io.github.koollsl.lsl.definitions.LslDefinitionData
import com.intellij.openapi.components.service
import com.intellij.openapi.util.TextRange
import com.intellij.psi.*
import com.intellij.psi.impl.source.resolve.ResolveCache
import com.intellij.util.IncorrectOperationException
import io.github.koollsl.lsl.inspections.LslInspectionSymbolCache
import io.github.koollsl.lsl.preprocessor.LslPreprocessorEngine
import io.github.koollsl.lsl.psi.*

class LslLValueReference(val element: LslLValue) :
    PsiReferenceBase<PsiElement>(element), PsiPolyVariantReference {

    private val engine: LslPreprocessorEngine =
        element.project.service<LslPreprocessorEngine>()

    override fun resolve(): PsiElement? {
        if (engine.isElementDisabled(element)) {
            return multiResolve(false).firstOrNull()?.element
        }

        // Search block locals and parameters first, then root globals, before checking includes.
        val scopedVariable = findScopedVariableInThisFile()
        if (scopedVariable != null) return scopedVariable

        val containingFile = element.containingFile as? LslFile
            ?: return multiResolve(false).firstOrNull()?.element
        if (!containingFile.virtualFile?.extension.equals("lslp", ignoreCase = true)) {
            return multiResolve(false).firstOrNull()?.element
        }

        val targetName = element.variableName ?: return null
        // Root-file globals use the local symbol cache; included globals use the root context.
        // A stale include snapshot is rebuilt lazily from the root and its current include graph.
        val variableInThisFile = findVariableInThisFile(containingFile, targetName)
        if (variableInThisFile != null) return variableInThisFile

        val includedVariable = findVariableInIncludedFiles(containingFile, targetName)
        if (includedVariable != null) return includedVariable

        return LslDefinitionData.getInstance(element.project).constants[targetName]
    }

    private fun findScopedVariableInThisFile(): PsiElement? {
        val targetName = element.variableName ?: return null
        val result = ArrayList<PsiElement>(2)
        var node: PsiElement? = element

        while (node != null) {
            when (node) {
                is LslStatementBlock -> {
                    val elementOffset = element.textOffset
                    var child = node.firstChild
                    val localVariables = ArrayList<LslStatementVariable>()

                    while (child != null) {
                        if (child.textOffset >= elementOffset) break
                        if (child is LslStatementVariable &&
                            child.name == targetName &&
                            !engine.isElementDisabled(child)
                        ) {
                            localVariables.add(child)
                        }
                        child = child.nextSibling
                    }

                    for (i in localVariables.indices.reversed()) {
                        result.add(localVariables[i])
                    }
                }

                is LslEvent -> node.arguments
                    .filter { it.name == targetName }
                    .forEach(result::add)

                is LslFunction -> node.arguments
                    .filter { it.name == targetName }
                    .forEach(result::add)

                is LslFile -> {
                    return result.firstOrNull()
                }
            }
            node = node.parent
        }
        return result.firstOrNull()
    }

    private fun findVariableInThisFile(file: LslFile, name: String): LslGlobalVariable? =
        LslFileSymbolCache.getSymbolsInThisFile(file)
            .globalVariables
            .lastOrNull { it.name == name }

    // Select active declarations for this root and map them to their original included-file PSI.
    private fun findVariableInIncludedFiles(file: LslFile, name: String): LslGlobalVariable? =
        file.project.service<LslInspectionSymbolCache>()
            .getActiveIncludedGlobals(file)
            .firstOrNull { it.name == name }

    override fun multiResolve(incompleteCode: Boolean): Array<ResolveResult> {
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
        element.variableNameIdentifier?.textRangeInParent ?: TextRange.EMPTY_RANGE

    override fun handleElementRename(newElementName: String): PsiElement {
        val identifier = element.variableNameIdentifier
            ?: throw IncorrectOperationException("LslLValue has no variable name identifier")
        return identifier.replace(LslElementFactory.createIdentifier(element.project, newElementName))
    }

    private fun collectResolutionCandidates(): Array<ResolveResult> {
        if (engine.isElementDisabled(element)) {
            return arrayOf(PsiElementResolveResult(element))
        }

        val targetName = element.variableName ?: return ResolveResult.EMPTY_ARRAY
        val result = ArrayList<ResolveResult>(2)
        var node: PsiElement? = element

        while (node != null) {
            when (node) {
                // 1. Local block scope: collect variables declared BEFORE this element in the same block
                is LslStatementBlock -> {
                    val elementOffset = element.textOffset
                    var child = node.firstChild
                    val localVars = ArrayList<LslStatementVariable>()

                    while (child != null) {
                        if (child.textOffset >= elementOffset) break
                        if (child is LslStatementVariable && child.name == targetName && !engine.isElementDisabled(child)) {
                            localVars.add(child)
                        }
                        child = child.nextSibling
                    }

                    // Traverse backwards for standard shadowing semantics
                    for (i in localVars.size - 1 downTo 0) {
                        result.add(PsiElementResolveResult(localVars[i]))
                    }
                }

                // 2. Event parameter scope
                is LslEvent -> {
                    val args = node.arguments
                    for (i in args.indices) {
                        val arg = args[i]
                        if (arg.name == targetName) {
                            result.add(PsiElementResolveResult(arg))
                        }
                    }
                }

                // 3. Function parameter scope
                is LslFunction -> {
                    val args = node.arguments
                    for (i in args.indices) {
                        val arg = args[i]
                        if (arg.name == targetName) {
                            result.add(PsiElementResolveResult(arg))
                        }
                    }
                }

                // 4. File-level scope: uses the Cached Value symbol table
                is LslFile -> {
                    // Early exit if resolved locally higher up the PSI stack
                    if (result.isNotEmpty()) {
                        return result.toTypedArray()
                    }

                    val symbols = LslFileSymbolCache.getSymbols(node)

                    // Local file globals (bottom-to-top preference)
                    for (i in symbols.globalVariables.size - 1 downTo 0) {
                        val globalVar = symbols.globalVariables[i]
                        if (globalVar.name == targetName) {
                            result.add(PsiElementResolveResult(globalVar))
                        }
                    }

                    // Included file globals (evaluated if no local global match)
                    if (result.isEmpty()) {
                        outer@ for (incFile in symbols.includedFiles) {
                            val incSymbols = LslFileSymbolCache.getSymbols(incFile)
                            for (globalVar in incSymbols.globalVariables) {
                                if (globalVar.name == targetName) {
                                    result.add(PsiElementResolveResult(globalVar))
                                    break@outer
                                }
                            }
                        }
                    }

                    // Built-in constants (Zero-allocation lookup)
                    if (result.isEmpty()) {
                        val builtinConstant = LslDefinitionData.getInstance(element.project).constants[targetName]
                        if (builtinConstant != null) {
                            result.add(PsiElementResolveResult(builtinConstant))
                        }
                    }

                    return if (result.isEmpty()) ResolveResult.EMPTY_ARRAY else result.toTypedArray()
                }
            }

            // Move up to parent node in PSI hierarchy
            node = node.parent
        }

        return if (result.isEmpty()) ResolveResult.EMPTY_ARRAY else result.toTypedArray()
    }
}