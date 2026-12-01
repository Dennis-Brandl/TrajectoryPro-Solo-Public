package com.trajectorypro.solo.library

import com.trajectorypro.solo.formkit.ui.DefaultImageResolver
import com.trajectorypro.solo.formkit.ui.ImageResolver
import com.trajectorypro.solo.library.pkg.packagedImageName
import java.io.File

/**
 * Resolves a form's image `src` / video `posterUrl` to the stored package image. [files] maps the
 * bare filename `imageRefs` derived at import to its blob file. Every non-packaged
 * `src` (`data:`, `http(s)`, empty, `No image selected`) goes to [DefaultImageResolver] (bytes for
 * `data:`, otherwise null; FormKit never hands `http(s)` here); an unmatched packaged name is null,
 * which draws the placeholder.
 */
class LibraryImageResolver(private val files: Map<String, File>) : ImageResolver {
    override fun resolve(src: String): Any? {
        val name = packagedImageName(src) ?: return DefaultImageResolver.resolve(src)
        return files[name]
    }
}
