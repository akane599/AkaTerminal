package com.ivarna.akassh.core.service

/** Which page an intent for MainActivity, such as a notification tap, opens. */
object LaunchTargets {
    const val EXTRA_TARGET_PAGE = "com.ivarna.akassh.extra.TARGET_PAGE"

    const val PAGE_TERMINAL = "terminal"
    const val PAGE_HOSTS = "hosts"
    const val PAGE_TUNNELS = "tunnels"

    enum class Page {
        /** A plain launch: stay where the app is. */
        NONE,
        TERMINAL,
        HOSTS,
        TUNNELS,
    }

    /** @param targetPage the intent's [EXTRA_TARGET_PAGE]. Any app may send it, so unknown values are ignored. */
    fun pageFor(targetPage: String?): Page = when (targetPage) {
        PAGE_TERMINAL -> Page.TERMINAL
        PAGE_HOSTS -> Page.HOSTS
        PAGE_TUNNELS -> Page.TUNNELS
        else -> Page.NONE
    }
}
