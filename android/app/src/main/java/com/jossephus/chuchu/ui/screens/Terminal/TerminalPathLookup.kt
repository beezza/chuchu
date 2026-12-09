package com.jossephus.chuchu.ui.screens.Terminal

import com.jossephus.chuchu.ui.screens.Files.FileBrowserEntry

/** What a path tapped in the terminal turned out to be on the host. */
sealed interface TerminalPathLookup {
    data class Found(val entry: FileBrowserEntry) : TerminalPathLookup

    /** Nothing at [path], the first absolute spelling tried. */
    data class Missing(val path: String) : TerminalPathLookup

    data class Failed(val message: String) : TerminalPathLookup
}
