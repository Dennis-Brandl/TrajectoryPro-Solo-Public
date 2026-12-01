package com.trajectorypro.solo

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.trajectorypro.solo.library.pkg.imageRefs
import java.io.File
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LibraryImageResolverTest {
    private val ctx get() = InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var rig: LibraryRig

    @Before fun setUp() {
        LibraryRig(ctx).close()
        rig = LibraryRig(ctx)
    }

    @After fun tearDown() = rig.close()

    @Test fun resolvesPackageImagesAndNothingElse() = runBlocking {
        val plan = rig.repo.plan(listOf(rig.uriOf("Spaghetti_Bolognese_Dinner(1.0.0).WFmasterX")))
        rig.repo.commit(plan, emptySet(), emptySet())
        val master = rig.store.transaction { allMasters() }.single()
        val spec = Json.parseToJsonElement(master.specJson) as JsonObject
        val resolver = rig.repo.imageResolverFor(spec)

        val name = rig.store.transaction { images(master.id) }.first().filename
        val file = resolver.resolve(name)
        assertTrue(file is File)
        assertTrue((file as File).isFile)
        assertTrue(imageRefs(spec).any { it.filename == name })

        assertNull(resolver.resolve("missing.png"))
        assertNull(resolver.resolve("https://example.com/a.png"))
        assertNull(resolver.resolve("No image selected"))
        assertEquals(3, (resolver.resolve("data:text/plain;base64,YWJj") as ByteArray).size)
    }

    @Test fun anUnknownWorkflowGetsAnEmptyResolver() = runBlocking {
        val resolver = rig.repo.imageResolverFor(Json.parseToJsonElement("""{"oid":"nope"}""") as JsonObject)
        assertNull(resolver.resolve("a.png"))
    }
}
