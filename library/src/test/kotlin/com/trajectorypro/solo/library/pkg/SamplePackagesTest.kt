package com.trajectorypro.solo.library.pkg

import com.trajectorypro.solo.library.zip.MemoryStaging
import com.trajectorypro.solo.library.zip.PackageKind
import com.trajectorypro.solo.library.zip.PackageRefused
import com.trajectorypro.solo.library.zip.Refusal
import com.trajectorypro.solo.library.zip.ZipLimits
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** Parses every vendored sample package (read through `packages/index.txt` from the classpath). */
class SamplePackagesTest {
    private val loader = SamplePackagesTest::class.java.classLoader

    private fun names(): List<String> =
        loader.getResourceAsStream("packages/index.txt")!!.bufferedReader().readLines().map { it.trim() }.filter { it.isNotEmpty() }

    private fun parse(name: String) =
        PackageParser.parse(name, { loader.getResourceAsStream("packages/$name")!! }, ZipLimits(), MemoryStaging())

    /** Resolved image count per `.WFmasterX`, as expected by the brief. */
    private val masterImages = mapOf(
        "Pizza_-_Counter_Order_Screen(1.0.0).WFmasterX" to 1,
        "Pizza_-_Make_and_Cook(1.0.0).WFmasterX" to 0,
        "Spaghetti_Bolognese_Dinner(1.0.0).WFmasterX" to 12,
        "Test_Loops-Scripts-Resources(1.0.1).WFmasterX" to 8,
        "Test_Of_User_Input_Elements(1.0.0).WFmasterX" to 0,
        // Brief expected 3. The package has 3 image entries and 3 refs, but all three refs share the
        // bare filename "Thing 1.png" (differing only in imageOid); Commander keys images by bare
        // filename and the first resolution wins (images.ts resolveImageRows), so 1 is correct.
        "Test_Sync_1(1.0.1).WFmasterX" to 1,
        // Brief expected 4: three "Thing 2.png" refs (distinct imageOids) collapse to one, plus Finish.jpg.
        "Test_Sync_2(1.0.0).WFmasterX" to 2,
        "Test_of_E-Signatures(1.0.0).WFmasterX" to 1,
        "Test_of_ISA88_Recipe(1.0.0).WFmasterX" to 0,
        "Test_of_Kitchen_Actions(1.0.0).WFmasterX" to 0,
        "Test_of_Select_Branches(1.0.0).WFmasterX" to 6,
        "Test_of_TRY_CATCH(1.0.1).WFmasterX" to 0,
    )

    @Test fun indexListsEverySample() {
        val all = names()
        assertEquals(19, all.size)
        assertEquals(12, all.count { it.endsWith(".WFmasterX") })
        assertEquals(6, all.count { ".WFenvir" in it || ".WFaction" in it })
        assertEquals(1, all.count { it.endsWith(".WFlibX") })
    }

    // Ruling R-P4: parse throws; it never returns kind REFUSED_V2.
    @Test fun envAndActionPackagesAreRefusedAsV2() {
        val v2 = names().filter { ".WFenvir" in it || ".WFaction" in it }
        assertEquals(6, v2.size)
        for (n in v2) assertEquals(Refusal.V2_PACKAGE, assertThrows<PackageRefused>(n) { parse(n) }.reason, n)
    }

    @Test fun everyMasterXParsesToOneWorkflowWithTheExpectedImages() {
        val masters = names().filter { it.endsWith(".WFmasterX") }
        assertEquals(masterImages.keys, masters.toSet())
        for (n in masters) {
            val p = parse(n)
            assertEquals(PackageKind.Kind.MASTER_X, p.kind, n)
            val w = p.workflows.single()
            assertEquals(masterImages.getValue(n), w.images.size, "resolved images in $n")
            assertTrue(w.name.isNotEmpty() && w.key.oid.isNotEmpty(), n)
        }
    }

    @Test fun syncPackagesCarryOneEnvironmentEach() {
        for (n in listOf("Test_Sync_1(1.0.1).WFmasterX", "Test_Sync_2(1.0.0).WFmasterX"))
            assertEquals(1, parse(n).workflows.single().environments.size, n)
    }

    @Test fun libraryHasFourteenWorkflows() {
        val p = parse("Workflow Test Library(1.0.0).WFlibX")
        assertEquals(PackageKind.Kind.LIBRARY_X, p.kind)
        assertEquals(14, p.workflows.size)
        val names = p.workflows.map { it.name }
        assertTrue("Simple Single Step" in names)
        assertTrue("Test Distribution of Workflows" in names)
        assertTrue(p.workflows.any { it.images.isNotEmpty() })
    }
}
