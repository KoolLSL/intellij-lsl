package io.github.koollsl.lsl.references

import com.intellij.openapi.components.service
import com.intellij.psi.util.CachedValueProvider
import com.intellij.psi.util.CachedValuesManager
import com.intellij.psi.util.PsiModificationTracker
import com.intellij.psi.util.PsiTreeUtil
import io.github.koollsl.lsl.preprocessor.LslIncludesCollector
import io.github.koollsl.lsl.preprocessor.LslPreprocessorEngine
import io.github.koollsl.lsl.psi.LslFile
import io.github.koollsl.lsl.psi.LslFunction
import io.github.koollsl.lsl.psi.LslGlobalVariable

class LslFileSymbols(
    val globalVariables: List<LslGlobalVariable>,
    val functions: List<LslFunction>,
    val includedFiles: List<LslFile>
)

class LslSymbolsInThisFile(
    val globalVariables: List<LslGlobalVariable>,
    val functions: List<LslFunction>
)

object LslFileSymbolCache {
    fun getSymbolsInThisFile(file: LslFile): LslSymbolsInThisFile =
        CachedValuesManager.getCachedValue(file) {
            val engine = file.project.service<LslPreprocessorEngine>()
            val globals = PsiTreeUtil.findChildrenOfType(file, LslGlobalVariable::class.java)
                .filter { !engine.isElementDisabled(it) }
            val functions = PsiTreeUtil.findChildrenOfType(file, LslFunction::class.java)
                .filter { !engine.isElementDisabled(it) }

            CachedValueProvider.Result.create(LslSymbolsInThisFile(globals, functions), file)
        }

    fun getSymbols(file: LslFile): LslFileSymbols {
        // Cache symbols per file; invalidates only on PSI modification count changes
        return CachedValuesManager.getCachedValue(file) {
            val symbolsInThisFile = getSymbolsInThisFile(file)

            // Retrieve preprocessor included files
            val rawIncludes = LslIncludesCollector.getInstance(file.project).getIncludedFiles(file)
            val includes = rawIncludes.filterIsInstance<LslFile>()

            CachedValueProvider.Result.create(
                LslFileSymbols(symbolsInThisFile.globalVariables, symbolsInThisFile.functions, includes),
                PsiModificationTracker.MODIFICATION_COUNT
            )
        }
    }
}