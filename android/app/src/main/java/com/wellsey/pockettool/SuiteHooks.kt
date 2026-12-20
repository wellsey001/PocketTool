package com.wellsey.pockettool

import android.content.Context
import android.content.Intent


/** What this app adds to its link with Knock-Off. Suite.java checks who's asking. */
object SuiteHooks : SuiteBase() {
    /** PocketTool's choices live in its page's storage. */
    override fun web() = true
}
