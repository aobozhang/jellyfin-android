package org.jellyfin.mobile.player.shortvideo

import kotlinx.serialization.Serializable
import org.jellyfin.sdk.model.api.CollectionType
import java.util.UUID

@Serializable
enum class ShortVideoSort {
    RECENT,
    RANDOM,
    NAME,
}

@Serializable
data class ShortVideoSource(
    val libraryId: String? = null,
    val folderId: String? = null,
    val displayName: String,
    val sort: ShortVideoSort = ShortVideoSort.RECENT,
) {
    val isLibrary: Boolean get() = libraryId != null
}

data class ShortVideoItem(
    val id: UUID,
    val name: String?,
    val path: String? = null,
)

data class ShortVideoLibrary(
    val id: UUID,
    val name: String,
    val collectionType: CollectionType?,
)
