package io.github.koollsl.lsl.inspections

import LslLanguage
import com.intellij.codeInspection.LocalInspectionTool
import com.intellij.codeInspection.ProblemHighlightType
import com.intellij.codeInspection.ProblemsHolder
import com.intellij.openapi.components.service
import com.intellij.psi.PsiElementVisitor
import io.github.koollsl.lsl.preprocessor.LslPreprocessorEngine
import io.github.koollsl.lsl.psi.LslElementVisitor
import io.github.koollsl.lsl.psi.LslExpressionFunctionCall
import io.github.koollsl.lsl.psi.LslFunction

class LslUndeclaredFunctionInspection : LocalInspectionTool() {
    override fun getDisplayName(): String = "Undeclared function"
    override fun getGroupDisplayName(): String = LslLanguage.INSTANCE.displayName
    override fun isEnabledByDefault(): Boolean = true
    override fun getStaticDescription(): String = getDisplayName()

    override fun buildVisitor(holder: ProblemsHolder, isOnTheFly: Boolean): PsiElementVisitor {
        // 1. Fetch file and preprocessor service ONCE per inspection pass
        val file = holder.file
        val preprocessorEngine = holder.project.service<LslPreprocessorEngine>()
        val symbolCache = holder.project.service<LslInspectionSymbolCache>()
        val isLslpRoot = file.virtualFile?.extension.equals("lslp", ignoreCase = true)
        val activeIncludedFunctionNames by lazy(LazyThreadSafetyMode.NONE) {
            if (isLslpRoot) symbolCache.getActiveIncludedFunctionNames(file) else emptySet()
        }

        return object : LslElementVisitor() {
            override fun visitExpressionFunctionCall(expressionFunctionCall: LslExpressionFunctionCall) {
                // 2. Preprocessor check FIRST before evaluating function calls
                if (preprocessorEngine.isDisabledText(file, expressionFunctionCall.textRange)) return

                // 3. Guard check: process non-empty function calls
                if (expressionFunctionCall.textRange.isEmpty) return

                // 4. Locate function identifier
                val identifier = expressionFunctionCall.functionNameIdentifier ?: return

                // 5. Resolve reference from identifier OR call expression
                val reference = identifier.reference ?: expressionFunctionCall.reference
                val resolved = reference?.resolve()
                val isIncludedFunction = (resolved as? LslFunction)
                    ?.containingFile
                    ?.virtualFile
                    ?.extension
                    ?.equals("lslm", ignoreCase = true) == true
                val isDisabledLocalFunction = (resolved as? LslFunction)
                    ?.takeIf { it.containingFile == file }
                    ?.let(preprocessorEngine::isElementDisabled) == true
                val isDeclared = if (isLslpRoot) {
                    if (isIncludedFunction || resolved == null) {
                        identifier.text in activeIncludedFunctionNames
                    } else {
                        !isDisabledLocalFunction
                    }
                } else {
                    resolved != null
                }

                // 6. Flag if no reference exists or resolution yields null
                if (!isDeclared) {
                    holder.registerProblem(
                        expressionFunctionCall,
                        "Undeclared function '${identifier.text}'",
                        ProblemHighlightType.ERROR,
                        identifier.textRangeInParent
                    )
                }
            }
        }
    }
}