package com.opentune.data.addons

/** Add-ons come only from the listener: there is no published catalog. */
object CommunityAddons {
    /** Drops the sources an earlier version added from its server's catalog. */
    suspend fun refresh(force: Boolean = false): Boolean {
        AddonStore.syncCommunity(emptyList())
        return true
    }
}
