package com.jossephus.chuchu.model

/** What a local tab (Transport.LocalShell) runs. */
enum class LocalEnvironment {
    /** The device's own /system/bin/sh, inside the app sandbox. */
    Android,

    /** The installed Linux rootfs, through PRoot (service/linux). */
    Linux,
}
