package com.flick.sender.media

/**
 * When a MediaStore re-read is worth acting on. Every resume re-queries MediaStore — Selected
 * Photos Access can change while the app is away, so the query itself always runs — but a read
 * that came back with exactly the rows already on screen has nothing to publish and nothing new
 * to fetch art for.
 */
internal object LibraryReloadPolicy {
    /**
     * A read worth publishing. [published] is the last read's rows and verdict, null until a
     * read has been published. Rows compare whole, not just by the fields a tile draws: a row
     * whose name alone changed is a renamed file, and the grid must show the new name.
     *
     * The completeness verdict counts too, because the folder scope is derived from it: the
     * same rows from a read that failed partway may no longer convict a chosen folder.
     */
    fun <T> worthPublishing(published: PublishedRead<T>?, items: List<T>, complete: Boolean): Boolean =
        published == null || published.complete != complete || published.items != items

    /**
     * A resume that arrives while the read the activity's creation started for the same access
     * is still running: that read began a moment ago and will see everything this one would.
     * A different access answer always reads again — the rows it may see are different.
     */
    fun resumeReadRedundant(inFlightAccess: MediaAccess?, access: MediaAccess): Boolean =
        inFlightAccess != null && inFlightAccess == access && access != MediaAccess.NONE
}

internal data class PublishedRead<T>(val items: List<T>, val complete: Boolean)
