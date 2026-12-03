package de.podolak.tools.twincat.st

import com.intellij.lang.Language
import com.intellij.openapi.fileTypes.LanguageFileType
import com.intellij.psi.PsiElement
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.sun.jna.Native
import com.sun.jna.Platform
import com.sun.jna.platform.win32.Kernel32
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ScaffoldSmokeTest {

    @Test
    fun `jvm 25 runtime is active`() {
        assertEquals(25, Runtime.version().feature(), "Expected JDK 25 runtime")
    }

    @Test
    fun `jna and jna-platform are available and functional`() {
        assertNotNull(Native::class.java)
        assertNotNull(Kernel32::class.java)
        assertTrue(Native.VERSION.isNotBlank(), "Expected non-blank JNA version")
        assertTrue(Native.VERSION_NATIVE.isNotBlank(), "Expected non-blank JNA native version")
        assertTrue(Platform.getOSType() >= 0, "Expected valid JNA platform OS type")
        assertTrue(Native.POINTER_SIZE > 0, "Expected JNA native dispatcher to initialize")
        println("Verified JNA ${Native.VERSION} (native ${Native.VERSION_NATIVE}, pointerSize=${Native.POINTER_SIZE}) on OS type ${Platform.getOSType()}")
    }

    @Test
    fun `intellij platform and test framework apis are available`() {
        assertNotNull(Language::class.java)
        assertNotNull(LanguageFileType::class.java)
        assertNotNull(PsiElement::class.java)
        assertNotNull(BasePlatformTestCase::class.java)
    }
}

class ScaffoldPlatformFixtureSmokeTest : BasePlatformTestCase() {

    fun testBasePlatformFixtureRunsUnderJUnitPlatform() {
        val psiFile = myFixture.configureByText("smoke.txt", "PROGRAM Main\nEND_PROGRAM\n")
        assertNotNull(psiFile)
        assertTrue(psiFile.text.contains("PROGRAM Main"))
    }
}
