package kt2ts.kspgenerator.utils

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

internal class ClassWriterTest {

    @Test
    fun `enum values const is the type name lower-camel-cased`() {
        assertEquals(
            "applicationEnvironmentEnumValues",
            ClassWriter.enumValuesConstName("ApplicationEnvironment"),
        )
        assertEquals("roleEnumValues", ClassWriter.enumValuesConstName("Role"))
    }

    @Test
    fun `enum values const only lowercases the first char`() {
        assertEquals("uRLSchemeEnumValues", ClassWriter.enumValuesConstName("URLScheme"))
    }
}
