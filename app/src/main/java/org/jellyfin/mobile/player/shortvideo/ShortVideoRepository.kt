package org.jellyfin.mobile.player.shortvideo

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.extensions.itemsApi
import org.jellyfin.sdk.api.client.extensions.userViewsApi
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.CollectionType
import org.jellyfin.sdk.model.api.ItemFields
import org.jellyfin.sdk.model.api.ItemSortBy
import org.jellyfin.sdk.model.api.SortOrder
import java.util.UUID

class ShortVideoRepository(private val apiClient: ApiClient) {
    private val itemsApi = apiClient.itemsApi
    private val userViewsApi = apiClient.userViewsApi

    suspend fun getLibraries(): List<ShortVideoLibrary> = withContext(Dispatchers.IO) {
        val excluded = setOf(CollectionType.MUSIC, CollectionType.BOOKS, CollectionType.PLAYLISTS)
        userViewsApi.getUserViews().content.items
            .filter { it.collectionType !in excluded }
            .mapNotNull { item ->
                item.id?.let { id ->
                    ShortVideoLibrary(
                        id = id,
                        name = item.name.orEmpty(),
                        collectionType = item.collectionType,
                    )
                }
            }
    }

    suspend fun getFolders(parentId: UUID): List<BaseItemDto> = withContext(Dispatchers.IO) {
        itemsApi.getItems(
            parentId = parentId,
            includeItemTypes = listOf(BaseItemKind.FOLDER),
            recursive = false,
            sortBy = listOf(ItemSortBy.SORT_NAME),
            fields = listOf(ItemFields.PATH),
            startIndex = 0,
            limit = FOLDER_LIMIT,
        ).content.items
    }

    suspend fun getVideos(
        parentId: UUID,
        sort: ShortVideoSort,
        startIndex: Int,
        limit: Int,
    ): ShortVideoPage = withContext(Dispatchers.IO) {
        val sortBy = when (sort) {
            ShortVideoSort.RECENT -> listOf(ItemSortBy.DATE_CREATED)
            ShortVideoSort.RANDOM -> listOf(ItemSortBy.RANDOM)
            ShortVideoSort.NAME -> listOf(ItemSortBy.SORT_NAME)
        }
        val sortOrder = when (sort) {
            ShortVideoSort.RECENT -> listOf(SortOrder.DESCENDING)
            ShortVideoSort.RANDOM -> listOf(SortOrder.ASCENDING)
            ShortVideoSort.NAME -> listOf(SortOrder.ASCENDING)
        }
        val response = itemsApi.getItems(
            parentId = parentId,
            includeItemTypes = VIDEO_TYPES,
            recursive = true,
            sortBy = sortBy,
            sortOrder = sortOrder,
            fields = listOf(ItemFields.PATH),
            startIndex = startIndex,
            limit = limit,
        ).content
        ShortVideoPage(
            items = response.items.mapNotNull { item ->
                item.id?.let { id ->
                    ShortVideoItem(
                        id = id,
                        name = item.name,
                        path = item.path,
                    )
                }
            },
            totalCount = response.totalRecordCount,
        )
    }

    data class ShortVideoPage(
        val items: List<ShortVideoItem>,
        val totalCount: Int,
    )

    companion object {
        private const val FOLDER_LIMIT = 100
        private val VIDEO_TYPES = listOf(
            BaseItemKind.VIDEO,
            BaseItemKind.MOVIE,
            BaseItemKind.EPISODE,
            BaseItemKind.MUSIC_VIDEO,
        )
    }
}
