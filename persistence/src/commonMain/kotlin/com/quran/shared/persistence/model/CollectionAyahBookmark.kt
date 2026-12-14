package com.quran.shared.persistence.model

import com.quran.shared.persistence.util.PlatformDateTime

/**
 * App-facing membership of an ayah in a collection.
 *
 * @param collectionId the id of the collection
 * @param bookmarkId the ayah's id (`sura:ayah`)
 * @param sura the sura number
 * @param ayah the ayah number
 * @param addedDate when the ayah was added to this collection
 */
data class CollectionAyahBookmark(
    val collectionId: String,
    val bookmarkId: String,
    val sura: Int,
    val ayah: Int,
    val addedDate: PlatformDateTime
)
