package io.github.koollsl.lsl.inspections

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.openapi.components.service
import io.github.koollsl.lsl.documentation.LslDocumentationProvider
import io.github.koollsl.lsl.psi.LslExpressionFunctionCall
import io.github.koollsl.lsl.psi.LslFunction
import io.github.koollsl.lsl.psi.LslGlobalVariable
import io.github.koollsl.lsl.psi.LslLValue

class LslContextualFunctionInspectionTest : BasePlatformTestCase() {
    fun testUndeclaredFunctionInspectionUsesEachRootDefinitions() {
        myFixture.addFileToProject(
            "K_BASE.lslm",
            """
#ifdef KOOL_TEST
TestFunction() {}
#endif
#ifndef KOOL_TEST
OtherFunction() {}
#endif
            """.trimIndent()
        )

        val enabledRoot = myFixture.addFileToProject(
            "Enabled.lslp",
            """
#define KOOL_TEST
#include K_BASE
default {
    state_entry() {
        TestFunction();
        OtherFunction();
    }
}
            """.trimIndent()
        )
        val disabledRoot = myFixture.addFileToProject(
            "Disabled.lslp",
            """
#include K_BASE
default {
    state_entry() {
        TestFunction();
        OtherFunction();
    }
}
            """.trimIndent()
        )
        myFixture.enableInspections(LslUndeclaredFunctionInspection())

        myFixture.openFileInEditor(enabledRoot.virtualFile!!)
        waitForIncludedFunction(enabledRoot, "TestFunction")
        val enabledProblems = undeclaredFunctionProblems()
        assertEquals(listOf("OtherFunction"), enabledProblems)
        val enabledCalls = PsiTreeUtil.findChildrenOfType(enabledRoot, LslExpressionFunctionCall::class.java)
        assertTrue(enabledCalls.first { it.functionName == "TestFunction" }.reference?.resolve() is LslFunction)
        assertNull(enabledCalls.first { it.functionName == "OtherFunction" }.reference?.resolve())

        myFixture.openFileInEditor(disabledRoot.virtualFile!!)
        waitForIncludedFunction(disabledRoot, "OtherFunction")
        val disabledProblems = undeclaredFunctionProblems()
        assertEquals(listOf("TestFunction"), disabledProblems)
        val disabledCalls = PsiTreeUtil.findChildrenOfType(disabledRoot, LslExpressionFunctionCall::class.java)
        assertNull(disabledCalls.first { it.functionName == "TestFunction" }.reference?.resolve())
        assertTrue(disabledCalls.first { it.functionName == "OtherFunction" }.reference?.resolve() is LslFunction)
    }

    fun testFunctionReferenceUsesRootDefinitionsForNavigationAndDocumentation() {
        val module = myFixture.addFileToProject(
            "ConditionalLibrary.lslm",
            """
#ifdef KOOL_TEST
// Available only to roots that define KOOL_TEST.
TestFunction() {}
#endif
            """.trimIndent()
        )
        myFixture.addFileToProject(
            "WrapperLibrary.lslm",
            """
#include ConditionalLibrary
            """.trimIndent()
        )
        val root = myFixture.addFileToProject(
            "ContextualNavigation.lslp",
            """
#define KOOL_TEST
#include WrapperLibrary
default {
    state_entry() {
        TestFunction();
    }
}
            """.trimIndent()
        )
        myFixture.openFileInEditor(root.virtualFile!!)
        waitForIncludedFunction(root, "TestFunction")

        val call = PsiTreeUtil.findChildOfType(root, LslExpressionFunctionCall::class.java)
        assertNotNull(call)
        val resolved = call!!.reference?.resolve() as? LslFunction
        assertNotNull(resolved)
        assertEquals(module, resolved!!.containingFile)
        assertEquals(
            resolved.generateDocumentation(),
            LslDocumentationProvider().generateDoc(resolved, call)
        )
        assertTrue(LslDocumentationProvider().generateDoc(resolved, call)!!.contains("TestFunction"))
    }

    fun testGlobalReferenceUsesEachRootDefinitionsThroughNestedIncludes() {
        val module = myFixture.addFileToProject(
            "ConditionalConfig.lslm",
            """
#ifdef HAS_CONFIG
integer CONFIG_VALUE = 1;
#else
integer CONFIG_VALUE = 2;
#endif
            """.trimIndent()
        )
        myFixture.addFileToProject(
            "ConfigWrapper.lslm",
            """
#include ConditionalConfig
            """.trimIndent()
        )
        val enabledRoot = myFixture.addFileToProject(
            "ConfiguredRoot.lslp",
            """
#define HAS_CONFIG
#include ConfigWrapper
default {
    state_entry() {
        integer value = CONFIG_VALUE;
    }
}
            """.trimIndent()
        )
        val defaultRoot = myFixture.addFileToProject(
            "DefaultRoot.lslp",
            """
#include ConfigWrapper
default {
    state_entry() {
        integer value = CONFIG_VALUE;
    }
}
            """.trimIndent()
        )

        myFixture.openFileInEditor(enabledRoot.virtualFile!!)
        waitForIncludedGlobal(enabledRoot, "CONFIG_VALUE", "1")
        val enabledValue = PsiTreeUtil.findChildrenOfType(enabledRoot, LslLValue::class.java)
            .first { it.variableName == "CONFIG_VALUE" }
        val enabledDeclaration = enabledValue.reference?.resolve() as? LslGlobalVariable
        assertNotNull(enabledDeclaration)
        assertEquals(module, enabledDeclaration!!.containingFile)
        assertEquals("1", enabledDeclaration.expression?.text)
        assertTrue(
            LslDocumentationProvider().generateDoc(enabledDeclaration, enabledValue)!!
                .contains("= 1")
        )

        myFixture.openFileInEditor(defaultRoot.virtualFile!!)
        waitForIncludedGlobal(defaultRoot, "CONFIG_VALUE", "2")
        val defaultValue = PsiTreeUtil.findChildrenOfType(defaultRoot, LslLValue::class.java)
            .first { it.variableName == "CONFIG_VALUE" }
        val defaultDeclaration = defaultValue.reference?.resolve() as? LslGlobalVariable
        assertNotNull(defaultDeclaration)
        assertEquals(module, defaultDeclaration!!.containingFile)
        assertEquals("2", defaultDeclaration.expression?.text)
        assertTrue(
            LslDocumentationProvider().generateDoc(defaultDeclaration, defaultValue)!!
                .contains("= 2")
        )
    }

    fun testLocalDeclarationsResolveBeforeIncludedDeclarations() {
        myFixture.addFileToProject(
            "LocalPriorityLibrary.lslm",
            """
integer SHARED_VALUE = 1;
SharedFunction() {}
            """.trimIndent()
        )
        val root = myFixture.addFileToProject(
            "LocalPriorityRoot.lslp",
            """
#include LocalPriorityLibrary
integer SHARED_VALUE = 2;
SharedFunction() {}
default {
    state_entry() {
        integer SHARED_VALUE = 3;
        SHARED_VALUE = 4;
        SharedFunction();
    }
}
            """.trimIndent()
        )
        myFixture.openFileInEditor(root.virtualFile!!)

        val functionCall = PsiTreeUtil.findChildOfType(root, LslExpressionFunctionCall::class.java)
        assertNotNull(functionCall)
        assertEquals(root, functionCall!!.reference?.resolve()?.containingFile)

        val references = PsiTreeUtil.findChildrenOfType(root, LslLValue::class.java)
            .filter { it.variableName == "SHARED_VALUE" }
        val assignmentReference = references.last()
        assertTrue(assignmentReference.reference?.resolve() is io.github.koollsl.lsl.psi.LslStatementVariable)
        assertEquals(root, assignmentReference.reference?.resolve()?.containingFile)
    }

    private fun undeclaredFunctionProblems(): List<String> =
        myFixture.doHighlighting()
            .filter { it.description?.startsWith("Undeclared function") == true }
            .mapNotNull { it.description?.substringAfter("Undeclared function '")?.substringBefore("'") }

    private fun waitForIncludedFunction(root: com.intellij.psi.PsiFile, name: String) {
        waitForSnapshot {
            project.service<LslInspectionSymbolCache>()
                .getActiveIncludedFunctions(root)
                .any { it.name == name }
        }
    }

    private fun waitForIncludedGlobal(root: com.intellij.psi.PsiFile, name: String, expression: String) {
        waitForSnapshot {
            project.service<LslInspectionSymbolCache>()
                .getActiveIncludedGlobals(root)
                .any { it.name == name && it.expression?.text == expression }
        }
    }

    private fun waitForSnapshot(isReady: () -> Boolean) {
        val deadline = System.nanoTime() + 5_000_000_000
        while (!isReady() && System.nanoTime() < deadline) {
            Thread.sleep(10)
        }
        assertTrue("Timed out waiting for the contextual symbol snapshot", isReady())
    }
}
