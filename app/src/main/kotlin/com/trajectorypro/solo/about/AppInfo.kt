package com.trajectorypro.solo.about

import com.trajectorypro.solo.BuildConfig

/** The app's name, version, copyright and licence, shared by the splash screen and About. */
object AppInfo {
    const val NAME = "Mission Solo"
    const val COPYRIGHT = "Copyright © 2026 Dennis L. Brandl"
    const val LICENSE = "Licensed under the Apache License, Version 2.0"
    const val LICENSE_URL = "https://www.apache.org/licenses/LICENSE-2.0"
    /** Where TrajectoryPro, including Mission Designer, is published. */
    const val PUBLIC_REPO_URL = "https://github.com/Dennis-Brandl/TrajectoryPro-Public"

    /** `Version 1.0.0` for this build. */
    fun versionLine(versionName: String = BuildConfig.VERSION_NAME): String = "Version $versionName"
}
