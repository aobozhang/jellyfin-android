package org.jellyfin.mobile.player.ui

import android.graphics.Color
import android.graphics.Matrix
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.view.GestureDetector
import android.view.Gravity
import android.view.Menu
import android.view.MenuItem
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.SeekBar
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.Player
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.jellyfin.mobile.R
import org.jellyfin.mobile.app.AppPreferences
import org.jellyfin.mobile.databinding.FragmentPlayerBinding
import org.jellyfin.mobile.player.PlayerViewModel
import org.jellyfin.mobile.player.shortvideo.ShortVideoItem
import org.jellyfin.mobile.player.shortvideo.ShortVideoLibrary
import org.jellyfin.mobile.player.shortvideo.ShortVideoRepository
import org.jellyfin.mobile.player.shortvideo.ShortVideoSort
import org.jellyfin.mobile.player.shortvideo.ShortVideoSource
import org.jellyfin.mobile.player.source.JellyfinMediaSource
import org.jellyfin.mobile.player.source.LocalJellyfinMediaSource
import org.jellyfin.mobile.utils.dip
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import java.util.Locale
import java.util.UUID
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt
import androidx.lifecycle.viewModelScope
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.extensions.userLibraryApi
import org.jellyfin.sdk.api.operations.UserLibraryApi

@Suppress("TooManyFunctions", "LargeClass")
class ShortVideoController(
    private val fragment: PlayerFragment,
    private val binding: FragmentPlayerBinding,
    private val viewModel: PlayerViewModel,
) : KoinComponent {
    private val appPreferences: AppPreferences by inject()
    private val apiClient: ApiClient by inject()
    private val userLibraryApi: UserLibraryApi = apiClient.userLibraryApi
    private val repository = ShortVideoRepository(apiClient)

    private val context get() = binding.root.context
    private val overlay get() = binding.shortVideoOverlay
    private val playerView: PlayerView get() = binding.playerView
    private val playerContainer: View get() = binding.playerContainer

    private var active = false
    private var controlsVisible = true

    private var source = ShortVideoSource(displayName = "")
    private val items = mutableListOf<ShortVideoItem>()
    private var currentIndex = 0
    private var totalCount = 0
    private var hasMore = false
    private var loadingPage = false
    private var targetItemId: UUID? = null
    private var readyItemId: UUID? = null
    private var lastRenderedMediaId: UUID? = null
    private var pendingNextAfterPage = false

    private var sourceJob: Job? = null
    private var pageJob: Job? = null
    private var sheetJob: Job? = null
    private var favoriteJob: Job? = null
    private var favoriteItemId: UUID? = null
    private var isFavorite = false

    // Zoom / aspect ratio
    private var zoomScale = 1f
    private var zoomPanStartX = 0f
    private var zoomPanStartY = 0f
    private var resizeModeIndex = 0
    private var rotationDegrees = 0
    private var rotationItemId: UUID? = null
    private val isZoomed get() = zoomScale > 1.001f

    // Source sheet
    private var sheetVisible = false
    private var libraries: List<ShortVideoLibrary> = emptyList()
    private val browseStack = mutableListOf<BrowseLevel>()
    private var selectedSort = ShortVideoSort.RECENT
    private var currentLevelVideoCount = 0

    private class BrowseLevel(
        val libraryId: UUID,
        val folderId: UUID?,
        val name: String,
    )

    // Gestures
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private var gestureDetector: GestureDetector? = null
    private var startX = 0f
    private var startY = 0f
    private var dragMode = DragMode.NONE
    private var swipeDirectionNext = false
    private var swipeTargetIndex = -1
    private var swipeBaseTranslation = 0f
    private var swipeProgress = 0f
    private var swipeCommitted = false
    private var swipeAnimating = false
    private var swipeGeneration = 0
    private var velocityTracker: VelocityTracker? = null
    private var isPressingSpeedUp = false
    private var isHorizontalSeeking = false
    private var seekStartPosition = 0L
    private var seekTimeAccumulator = 0L
    private var mediaDuration = 0L
    private var isScrubbing = false

    private enum class DragMode {
        NONE,
        HORIZONTAL,
        VERTICAL,
        ZOOM_PAN,
    }

    private val handler = Handler(Looper.getMainLooper())
    private val progressRunnable = object : Runnable {
        override fun run() {
            if (!active) return
            updateProgress()
            handler.postDelayed(this, PROGRESS_UPDATE_INTERVAL_MS)
        }
    }

    private val hideSeekOverlayAction = Runnable {
        binding.seekOverlayLayout.isVisible = false
    }

    fun attach() {
        gestureDetector = GestureDetector(
            context,
            object : GestureDetector.SimpleOnGestureListener() {
                override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                    setControlsVisible(!controlsVisible)
                    return true
                }

                override fun onDoubleTap(e: MotionEvent): Boolean {
                    if (!swipeAnimating) toggleZoomAt(e.x, e.y)
                    return true
                }

                override fun onLongPress(e: MotionEvent) {
                    if (!appPreferences.exoPlayerAllowPressSpeedUp) return
                    isPressingSpeedUp = true
                    fragment.onPressSpeedUp(true)
                }
            },
        )

        wireOverlayViews()
        playerContainer.addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            if (rotationDegrees % 180 != 0 &&
                (right - left != oldRight - oldLeft || bottom - top != oldBottom - oldTop)
            ) {
                applyRotation()
            }
        }
        observeState()
    }

    private fun observeState() {
        val owner = fragment.viewLifecycleOwner
        viewModel.queueManager.currentMediaSource.observe(owner) { mediaSource ->
            if (active) onMediaSourceChanged(mediaSource)
        }
        viewModel.playerState.observe(owner) { state ->
            if (!active) return@observe
            if (state == Player.STATE_READY) {
                val mediaSource = viewModel.mediaSourceOrNull ?: return@observe
                if (mediaSource.itemId == targetItemId) onItemReady(mediaSource)
            }
            updatePlayPauseIcon()
        }
        viewModel.error.observe(owner) { message ->
            if (active && !message.isNullOrBlank()) {
                showStateCard(R.string.short_video_error_title, R.string.short_video_error_message)
            }
        }
    }

    fun activate(sourceOverride: ShortVideoSource? = null) {
        if (active) return
        active = true
        controlsVisible = true
        selectedSort = (sourceOverride ?: appPreferences.shortVideoDefaultSource)?.sort ?: ShortVideoSort.RECENT
        resizeModeIndex = 0
        applyResizeMode()
        resetRotation()
        resetPageVisuals()
        resetZoom()
        itemCount = 0
        overlay.shortRoot.isVisible = true
        overlay.shortSwipeCard.isVisible = false
        overlay.shortPlaceholderCard.isVisible = false
        overlay.shortStateCard.isVisible = false
        overlay.shortSourceSheet.isVisible = false
        sheetVisible = false
        hideSeekOverlayAction.run()
        setControlsVisible(true)

        viewModel.shortVideoEndedHandler = { handlePlaybackEnded() }
        val defaultSource = appPreferences.shortVideoDefaultSource
        when {
            sourceOverride != null -> loadSource(sourceOverride)
            defaultSource != null && defaultSource.isLibrary -> loadSource(defaultSource)
            else -> useCurrentQueue()
        }
        handler.removeCallbacks(progressRunnable)
        handler.post(progressRunnable)
    }

    fun deactivate() {
        active = false
        handler.removeCallbacks(progressRunnable)
        sourceJob?.cancel()
        pageJob?.cancel()
        sheetJob?.cancel()
        favoriteJob?.cancel()
        sourceJob = null
        pageJob = null
        sheetJob = null
        favoriteJob = null
        closeSourceSheet()
        hideSeekOverlayAction.run()
        resetPageVisuals()
        resetZoom()
        resetResizeMode()
        resetRotation()
        overlay.shortRoot.isVisible = false
        overlay.shortPlaceholderCard.isVisible = false
        overlay.shortSwipeCard.isVisible = false
        overlay.shortStateCard.isVisible = false
        handler.removeCallbacks(hideSeekOverlayAction)
        viewModel.shortVideoEndedHandler = null
    }

    fun hideForPictureInPicture(hidden: Boolean) {
        if (!active) return
        overlay.shortRoot.isVisible = !hidden
    }

    fun handleBack(): Boolean {
        if (!active) return false
        if (sheetVisible) {
            closeSourceSheet()
            return true
        }
        fragment.onShortVideoBack()
        return true
    }

    // region Source loading

    private fun useCurrentQueue() {
        resetPageVisuals()
        val (initialIds, initialIndex) = viewModel.queueManager.getInitialQueueSnapshot()
        val (currentIds, currentQueueIndex) = viewModel.queueManager.getQueueSnapshot()
        val ids = currentIds.ifEmpty { initialIds }
        if (ids.isEmpty()) {
            showStateCard(R.string.short_video_empty_title, R.string.short_video_empty_message)
            return
        }
        val mediaSource = viewModel.mediaSourceOrNull
        source = ShortVideoSource(displayName = context.getString(R.string.short_video_current_queue))
        items.clear()
        items.addAll(
            ids.map { id ->
                val media = mediaSource?.takeIf { it.itemId == id }
                ShortVideoItem(id, media?.getName(context) ?: media?.item?.name, media?.item?.path)
            },
        )
        totalCount = items.size
        hasMore = false
        val startIndex = ids.indexOf(mediaSource?.itemId).takeIf { it >= 0 }
            ?: (if (currentIds.isNotEmpty()) currentQueueIndex else initialIndex).coerceIn(items.indices)
        currentIndex = startIndex
        queueManagerSetQueue(ids, startIndex, preferRemote = mediaSource !is LocalJellyfinMediaSource)

        updateSourceChip()
        updateIndexLabel()
        val target = items[startIndex]
        if (mediaSource?.itemId == target.id && viewModel.playerState.value == Player.STATE_READY) {
            targetItemId = target.id
            readyItemId = target.id
            updateBottomInfo(mediaSource)
            overlay.shortPlaceholderCard.isVisible = false
            overlay.shortStateCard.isVisible = false
            resetZoom()
            loadRotationFor(target.id)
            viewModel.queueManager.prefetchNext()
        } else {
            targetItemId = target.id
            readyItemId = null
            showLoadingPlaceholder(target)
            launchSwitch(startIndex)
        }
    }

    private fun queueManagerSetQueue(ids: List<UUID>, index: Int, preferRemote: Boolean) {
        viewModel.queueManager.setQueue(ids, index, preferRemote)
    }

    private fun loadSource(newSource: ShortVideoSource) {
        resetPageVisuals()
        sourceJob?.cancel()
        pageJob?.cancel()
        loadingPage = false
        source = newSource
        selectedSort = newSource.sort
        items.clear()
        currentIndex = 0
        totalCount = 0
        hasMore = false
        targetItemId = null
        readyItemId = null
        updateSourceChip()
        updateIndexLabel()
        overlay.shortStateCard.isVisible = false
        applyFavoriteState(null, false)
        showLoadingPlaceholder(null)

        val parentId = sourceParentId(newSource) ?: run {
            showStateCard(R.string.short_video_error_title, R.string.short_video_error_message)
            return
        }
        sourceJob = fragment.viewLifecycleOwner.lifecycleScope.launch {
            val result = runCatching {
                repository.getVideos(
                    parentId = parentId,
                    sort = newSource.sort,
                    startIndex = 0,
                    limit = PAGE_SIZE,
                )
            }
            if (!active) return@launch
            result.onSuccess { page ->
                if (page.items.isEmpty()) {
                    showStateCard(R.string.short_video_empty_title, R.string.short_video_empty_message)
                    return@launch
                }
                items.addAll(page.items)
                totalCount = page.totalCount
                hasMore = items.size < totalCount
                queueManagerSetQueue(items.map { it.id }, 0, preferRemote = true)
                updateIndexLabel()
                targetItemId = items[0].id
                launchSwitch(0)
            }.onFailure {
                showStateCard(R.string.short_video_error_title, R.string.short_video_error_message)
            }
        }
    }

    private fun sourceParentId(source: ShortVideoSource): UUID? {
        val raw = source.folderId ?: source.libraryId ?: return null
        return runCatching { UUID.fromString(raw) }.getOrNull()
    }

    private fun launchSwitch(index: Int, playWhenReady: Boolean = true) {
        val item = items.getOrNull(index) ?: return
        viewModel.viewModelScope.launch {
            val ok = viewModel.queueManager.jumpTo(
                index = index,
                playWhenReady = playWhenReady,
                preferRemote = source.isLibrary,
            )
            if (!ok && active && targetItemId == item.id) {
                showStateCard(R.string.short_video_error_title, R.string.short_video_error_message)
            }
        }
    }

    private fun switchToIndex(index: Int) {
        val item = items.getOrNull(index) ?: return
        if (index !in items.indices) return
        currentIndex = index
        targetItemId = item.id
        readyItemId = null
        applyFavoriteState(null, false)
        resetZoom()
        updateIndexLabel()
        showLoadingPlaceholder(item)
        maybeLoadMore()
        launchSwitch(index)
    }

    private fun maybeLoadMore() {
        if (!source.isLibrary || loadingPage || !hasMore) return
        if (currentIndex < items.size - PAGE_LOAD_THRESHOLD) return
        loadNextPage()
    }

    private fun loadNextPage() {
        if (!source.isLibrary || loadingPage || !hasMore) return
        val parentId = sourceParentId(source) ?: return
        loadingPage = true
        pageJob = fragment.viewLifecycleOwner.lifecycleScope.launch {
            val result = runCatching {
                repository.getVideos(
                    parentId = parentId,
                    sort = source.sort,
                    startIndex = items.size,
                    limit = PAGE_SIZE,
                )
            }
            loadingPage = false
            if (!active) return@launch
            result.onSuccess { page ->
                val known = items.mapTo(HashSet()) { it.id }
                val fresh = page.items.filterNot { known.contains(it.id) }
                val firstNewIndex = items.size
                if (fresh.isNotEmpty()) {
                    items.addAll(fresh)
                    viewModel.queueManager.appendToQueue(fresh.map { it.id })
                }
                totalCount = page.totalCount.coerceAtLeast(items.size)
                // shortcut: random sort may repeat items across pages; stop when a page yields nothing new
                hasMore = items.size < totalCount && fresh.isNotEmpty()
                updateIndexLabel()
                if (pendingNextAfterPage) {
                    pendingNextAfterPage = false
                    if (fresh.isNotEmpty()) {
                        switchToIndex(firstNewIndex)
                    }
                }
            }.onFailure {
                val wasPending = pendingNextAfterPage
                hasMore = false
                pendingNextAfterPage = false
                if (wasPending) showStateCard(R.string.short_video_error_title, R.string.short_video_error_message)
            }
        }
    }

    private suspend fun handlePlaybackEnded(): Boolean {
        if (source.isLibrary && currentIndex >= items.lastIndex && hasMore) {
            pendingNextAfterPage = true
            loadNextPage()
            return true
        }
        return viewModel.queueManager.nextLoop()
    }

    private fun onMediaSourceChanged(mediaSource: JellyfinMediaSource) {
        val id = mediaSource.itemId
        if (id != lastRenderedMediaId) {
            lastRenderedMediaId = id
            resetZoom()
        }
        loadRotationFor(id)
        val index = items.indexOfFirst { it.id == id }
        if (index >= 0 && index != currentIndex) {
            currentIndex = index
            updateIndexLabel()
        }
        if (id != targetItemId) {
            targetItemId = id
            readyItemId = null
            updateBottomInfo(mediaSource)
            showLoadingPlaceholder(items.getOrNull(index) ?: ShortVideoItem(id, mediaSource.getName(context), mediaSource.item?.path), mediaSource)
        } else {
            if (!swipeAnimating) {
                updateBottomInfo(mediaSource)
                if (overlay.shortPlaceholderCard.isVisible) {
                    overlay.shortPlaceholderTitle.text = mediaSource.getName(context)
                }
            }
        }
    }

    private fun onItemReady(mediaSource: JellyfinMediaSource) {
        readyItemId = mediaSource.itemId
        loadRotationFor(mediaSource.itemId)
        overlay.shortStateCard.isVisible = false
        if (!swipeAnimating) hideLoadingPlaceholder()
        updateBottomInfo(mediaSource)
        updatePlayPauseIcon()
        maybeLoadMore()
    }

    // endregion

    // region UI updates

    private var itemCount = 0
        get() = if (totalCount > 0) totalCount else items.size

    private fun updateSourceChip() {
        overlay.shortSourceName.text = source.displayName
    }

    private fun updateIndexLabel() {
        val count = itemCount
        overlay.shortIndex.text = if (items.isEmpty()) "" else "${currentIndex + 1} / $count"
    }

    private fun updateBottomInfo(mediaSource: JellyfinMediaSource?) {
        val item = items.getOrNull(currentIndex)
        overlay.shortTitle.text = mediaSource?.getName(context)?.takeIf { it.isNotBlank() }
            ?: itemTitle(item)
        overlay.shortSubtitle.text = source.displayName
        if (mediaSource != null) {
            applyFavoriteState(mediaSource.itemId, mediaSource.item?.userData?.isFavorite == true)
        }
    }

    private fun applyFavoriteState(itemId: UUID?, favorite: Boolean) {
        if (itemId != favoriteItemId) {
            favoriteItemId = itemId
            isFavorite = favorite
        } else if (favoriteJob?.isActive != true) {
            isFavorite = favorite
        }
        updateFavoriteButton()
    }

    private fun updateFavoriteButton() {
        overlay.shortFavoriteButton.setImageResource(
            if (isFavorite) R.drawable.ic_favorite_white_24dp else R.drawable.ic_favorite_border_white_24dp,
        )
        overlay.shortFavoriteButton.contentDescription = context.getString(
            if (isFavorite) R.string.short_video_unfavorite else R.string.short_video_favorite,
        )
        if (isFavorite) {
            overlay.shortFavoriteButton.setColorFilter(ContextCompat.getColor(context, R.color.jellyfin_accent))
        } else {
            overlay.shortFavoriteButton.clearColorFilter()
        }
    }

    private fun toggleFavorite() {
        val itemId = viewModel.mediaSourceOrNull?.itemId ?: return
        val target = !isFavorite
        favoriteJob?.cancel()
        applyFavoriteState(itemId, target)
        favoriteJob = fragment.viewLifecycleOwner.lifecycleScope.launch {
            val result = try {
                val response = if (target) {
                    userLibraryApi.markFavoriteItem(itemId = itemId)
                } else {
                    userLibraryApi.unmarkFavoriteItem(itemId = itemId)
                }
                Result.success(response.content.isFavorite)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }
            if (!active || favoriteItemId != itemId) return@launch
            result.onSuccess { favorite ->
                isFavorite = favorite
                updateFavoriteButton()
            }.onFailure {
                isFavorite = !target
                updateFavoriteButton()
            }
        }
    }

    private fun itemTitle(item: ShortVideoItem?): String {
        if (item == null) return ""
        return item.name?.takeIf { it.isNotBlank() }
            ?: item.path?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
            ?: ""
    }

    private fun showLoadingPlaceholder(item: ShortVideoItem?, mediaSource: JellyfinMediaSource? = null) {
        val card = overlay.shortPlaceholderCard
        card.animate().cancel()
        card.alpha = 1f
        card.translationY = 0f
        card.isVisible = true
        overlay.shortPlaceholderProgress.isVisible = true
        overlay.shortPlaceholderTitle.text = mediaSource?.getName(context) ?: itemTitle(item)
        overlay.shortPlaceholderSubtitle.text = source.displayName
        overlay.shortStateCard.isVisible = false
    }

    private fun hideLoadingPlaceholder() {
        val card = overlay.shortPlaceholderCard
        if (!card.isVisible) return
        card.animate().cancel()
        card.animate()
            .alpha(0f)
            .setDuration(PLACEHOLDER_FADE_MS)
            .withEndAction {
                if (card.alpha == 0f) card.isVisible = false
            }
            .start()
    }

    private fun showStateCard(titleRes: Int, messageRes: Int) {
        overlay.shortPlaceholderCard.isVisible = false
        overlay.shortSwipeCard.isVisible = false
        overlay.shortStateCard.isVisible = true
        overlay.shortStateTitle.setText(titleRes)
        overlay.shortStateMessage.setText(messageRes)
    }

    private fun setControlsVisible(visible: Boolean) {
        controlsVisible = visible
        overlay.shortTopBar.isVisible = visible
        overlay.shortRightRail.isVisible = visible
        overlay.shortBottomCard.isVisible = visible
        overlay.shortZoomBadge.isVisible = visible && isZoomed
    }

    private fun updateProgress() {
        val player = viewModel.playerOrNull ?: return
        val duration = player.duration
        val position = player.currentPosition.coerceAtLeast(0L)
        if (!isScrubbing) {
            val progress = if (duration > 0) ((position * SEEK_MAX) / duration).toInt() else 0
            overlay.shortSeekbar.progress = progress.coerceIn(0, SEEK_MAX)
            overlay.shortTime.text = if (duration > 0) {
                "${formatTime(position)} / ${formatTime(duration)}"
            } else {
                formatTime(position)
            }
        }
        updatePlayPauseIcon()
    }

    private fun updatePlayPauseIcon() {
        val player = viewModel.playerOrNull
        val showPause = player != null && (player.playWhenReady || player.isPlaying)
        val icon = if (showPause) R.drawable.ic_pause_white_24dp else R.drawable.ic_play_white_24dp
        val desc = if (showPause) R.string.short_video_pause else R.string.short_video_play
        if (overlay.shortPlayPauseButton.tag != icon) {
            overlay.shortPlayPauseButton.setImageResource(icon)
            overlay.shortPlayPauseButton.contentDescription = context.getString(desc)
            overlay.shortPlayPauseButton.tag = icon
        }
    }

    private fun formatTime(timeMs: Long): String {
        val totalSeconds = (timeMs / 1000).coerceAtLeast(0)
        val hours = totalSeconds / 3600
        val minutes = (totalSeconds % 3600) / 60
        val seconds = totalSeconds % 60
        return if (hours > 0) {
            String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
        } else {
            String.format(Locale.US, "%02d:%02d", minutes, seconds)
        }
    }

    // endregion

    // region Zoom / resize

    private fun textureView(): android.view.TextureView? =
        playerView.videoSurfaceView as? android.view.TextureView

    private fun overlayToContainerX(x: Float): Float {
        val overlayLocation = IntArray(2).also(overlay.shortRoot::getLocationInWindow)
        val containerLocation = IntArray(2).also(playerContainer::getLocationInWindow)
        return x + overlayLocation[0] - containerLocation[0]
    }

    private fun overlayToContainerY(y: Float): Float {
        val overlayLocation = IntArray(2).also(overlay.shortRoot::getLocationInWindow)
        val containerLocation = IntArray(2).also(playerContainer::getLocationInWindow)
        return y + overlayLocation[1] - containerLocation[1]
    }

    private fun videoRectInContainer(): RectF {
        val texture = textureView()
        val containerWidth = playerContainer.width.toFloat()
        val containerHeight = playerContainer.height.toFloat()
        if (texture == null || texture.width <= 0 || texture.height <= 0) {
            return RectF(0f, 0f, containerWidth, containerHeight)
        }
        var left = 0f
        var top = 0f
        var current: View? = texture
        while (current != null && current !== playerContainer) {
            left += current.left
            top += current.top
            current = current.parent as? View
        }
        val rect = RectF(left, top, left + texture.width, top + texture.height)
        if (rotationDegrees % 360 == 0) return rect
        val centerX = playerView.left + playerView.width / 2f
        val centerY = playerView.top + playerView.height / 2f
        Matrix().apply { setRotate(rotationDegrees.toFloat(), centerX, centerY) }.mapRect(rect)
        return rect
    }

    private fun clampZoomTranslation(scale: Float, tx: Float, ty: Float, base: RectF = videoRectInContainer()): Pair<Float, Float> {
        val containerWidth = playerContainer.width.toFloat()
        val containerHeight = playerContainer.height.toFloat()
        if (containerWidth <= 0f || containerHeight <= 0f) return 0f to 0f
        val cx = containerWidth / 2f
        val cy = containerHeight / 2f
        val left = cx + (base.left - cx) * scale
        val right = cx + (base.right - cx) * scale
        val top = cy + (base.top - cy) * scale
        val bottom = cy + (base.bottom - cy) * scale
        val clampedX = if (right - left <= containerWidth) {
            (containerWidth - left - right) / 2f
        } else {
            tx.coerceIn(containerWidth - right, -left)
        }
        val clampedY = if (bottom - top <= containerHeight) {
            (containerHeight - top - bottom) / 2f
        } else {
            ty.coerceIn(containerHeight - bottom, -top)
        }
        return clampedX to clampedY
    }

    private fun toggleZoomAt(x: Float, y: Float) {
        if (isZoomed) {
            zoomScale = 1f
            animateZoomTo(1f, 0f, 0f)
            updateZoomBadge()
            return
        }
        val texture = textureView() ?: return
        if (texture.width <= 0 || texture.height <= 0) return
        val base = videoRectInContainer()
        val containerWidth = playerContainer.width.toFloat()
        val containerHeight = playerContainer.height.toFloat()
        if (containerWidth <= 0f || containerHeight <= 0f) return
        // Cover the viewport at zoom so the video expands outside the fitted letterbox frame.
        val coverScale = max(containerWidth / base.width(), containerHeight / base.height())
        val scale = max(DOUBLE_TAP_ZOOM, coverScale)
        val cx = containerWidth / 2f
        val cy = containerHeight / 2f
        val px = overlayToContainerX(x)
        val py = overlayToContainerY(y)
        val anchor = base.contains(px, py)
        val rawTx = if (anchor) (px - cx) * (1f - scale) else 0f
        val rawTy = if (anchor) (py - cy) * (1f - scale) else 0f
        val (tx, ty) = clampZoomTranslation(scale, rawTx, rawTy, base)
        playerContainer.pivotX = cx
        playerContainer.pivotY = cy
        zoomScale = scale
        animateZoomTo(scale, tx, ty)
        updateZoomBadge()
    }

    private fun animateZoomTo(scale: Float, translationX: Float, translationY: Float) {
        val container = playerContainer
        container.animate().cancel()
        container.animate()
            .scaleX(scale)
            .scaleY(scale)
            .translationX(translationX)
            .translationY(translationY)
            .setDuration(ZOOM_ANIMATION_MS)
            .start()
    }

    private fun resetZoom() {
        zoomScale = 1f
        val container = playerContainer
        container.animate().cancel()
        container.scaleX = 1f
        container.scaleY = 1f
        container.translationX = 0f
        container.translationY = 0f
        updateZoomBadge()
    }

    private fun beginZoomPan() {
        val container = playerContainer
        container.animate().cancel()
        container.scaleX = zoomScale
        container.scaleY = zoomScale
        zoomPanStartX = container.translationX
        zoomPanStartY = container.translationY
    }

    private fun updateZoomPan(dx: Float, dy: Float) {
        val (tx, ty) = clampZoomTranslation(zoomScale, zoomPanStartX + dx, zoomPanStartY + dy)
        playerContainer.translationX = tx
        playerContainer.translationY = ty
    }

    private fun updateZoomBadge() {
        val zoomed = isZoomed
        overlay.shortZoomBadge.isVisible = zoomed && controlsVisible
        if (zoomed) {
            overlay.shortZoomText.text = context.getString(R.string.short_video_zoom_level, formatZoom(DOUBLE_TAP_ZOOM))
        }
    }

    private fun formatZoom(scale: Float): String {
        val rounded = scale.roundToInt()
        return if (abs(scale - rounded) < 0.01f) rounded.toString() else String.format(Locale.US, "%.1f", scale)
    }

    private fun applyResizeMode() {
        playerView.resizeMode = RESIZE_MODES[resizeModeIndex]
        overlay.shortAspectButton.setImageResource(RESIZE_ICONS[resizeModeIndex])
        overlay.shortAspectButton.contentDescription = context.getString(RESIZE_DESCRIPTIONS[resizeModeIndex])
    }

    private fun cycleResizeMode() {
        resetZoom()
        resizeModeIndex = (resizeModeIndex + 1) % RESIZE_MODES.size
        applyResizeMode()
    }

    private fun resetResizeMode() {
        playerView.resizeMode = RESIZE_MODES[0]
    }

    private fun loadRotationFor(itemId: UUID) {
        if (rotationItemId == itemId) return
        rotationItemId = itemId
        rotationDegrees = appPreferences.getShortVideoRotation(itemId)
        applyRotation()
    }

    private fun cycleRotation() {
        resetZoom()
        rotationDegrees = (rotationDegrees + 90) % 360
        applyRotation()
        rotationItemId?.let { appPreferences.setShortVideoRotation(it, rotationDegrees) }
    }

    private fun resetRotation() {
        rotationItemId = null
        rotationDegrees = 0
        applyRotation()
    }

    private fun applyRotation() {
        val quarterTurn = rotationDegrees % 180 != 0
        val containerWidth = playerContainer.width
        val containerHeight = playerContainer.height
        val rotated = quarterTurn && containerWidth > 0 && containerHeight > 0
        val width = if (rotated) containerHeight else ViewGroup.LayoutParams.MATCH_PARENT
        val height = if (rotated) containerWidth else ViewGroup.LayoutParams.MATCH_PARENT
        val params = playerView.layoutParams
        if (params.width != width || params.height != height) {
            params.width = width
            params.height = height
            if (params is FrameLayout.LayoutParams) params.gravity = Gravity.CENTER
            playerView.layoutParams = params
        }
        playerView.rotation = rotationDegrees.toFloat()
        overlay.shortRotateButton.contentDescription =
            context.getString(R.string.short_video_rotate_degrees, rotationDegrees)
    }

    // endregion

    // region Wiring

    private fun wireOverlayViews() {
        overlay.shortBackButton.setOnClickListener { fragment.onShortVideoBack() }
        overlay.shortNormalButton.setOnClickListener { fragment.exitShortVideoMode() }
        overlay.shortFavoriteButton.setOnClickListener { toggleFavorite() }
        overlay.shortStateBack.setOnClickListener { fragment.onShortVideoBack() }
        overlay.shortStateSwitch.setOnClickListener { openSourceSheet() }
        overlay.shortSourceChip.setOnClickListener { openSourceSheet() }
        overlay.shortAspectButton.setOnClickListener { cycleResizeMode() }
        overlay.shortRotateButton.setOnClickListener { cycleRotation() }
        overlay.shortSpeedButton.setOnClickListener { showSpeedMenu() }
        overlay.shortSubtitlesButton.setOnClickListener { showSubtitlesMenu() }
        overlay.shortAudioButton.setOnClickListener { showAudioMenu() }
        overlay.shortMoreButton.setOnClickListener { showMoreMenu() }
        overlay.shortPlayPauseButton.setOnClickListener {
            val player = viewModel.playerOrNull ?: return@setOnClickListener
            if (player.isPlaying || player.playWhenReady) viewModel.pause() else viewModel.play()
            updatePlayPauseIcon()
        }
        overlay.shortRoot.setOnTouchListener(::handleTouch)
        overlay.shortStateCard.setOnTouchListener(::handleTouch)

        overlay.shortSeekbar.setOnSeekBarChangeListener(
            object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    val duration = viewModel.playerOrNull?.duration ?: 0L
                    if (duration > 0) {
                        val position = duration * progress / SEEK_MAX
                        overlay.shortTime.text = "${formatTime(position)} / ${formatTime(duration)}"
                    }
                }

                override fun onStartTrackingTouch(seekBar: SeekBar?) {
                    isScrubbing = true
                }

                override fun onStopTrackingTouch(seekBar: SeekBar?) {
                    isScrubbing = false
                    val player = viewModel.playerOrNull ?: return
                    val duration = player.duration
                    if (duration > 0 && seekBar != null) {
                        player.seekTo(duration * seekBar.progress / SEEK_MAX)
                    }
                }
            },
        )

        // Source sheet
        overlay.shortSheetScrim.setOnClickListener { closeSourceSheet() }
        overlay.shortSheetClose.setOnClickListener { closeSourceSheet() }
        overlay.shortSheetUp.setOnClickListener { navigateUpSheet() }
        overlay.shortSheetPlay.setOnClickListener { confirmSheetSource() }
        overlay.shortSortRecent.setOnClickListener { selectSort(ShortVideoSort.RECENT) }
        overlay.shortSortRandom.setOnClickListener { selectSort(ShortVideoSort.RANDOM) }
        overlay.shortSortName.setOnClickListener { selectSort(ShortVideoSort.NAME) }
        updateSortButtons()
    }

    private fun handleTouch(view: View, event: MotionEvent): Boolean {
        gestureDetector?.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                startX = event.x
                startY = event.y
                dragMode = DragMode.NONE
                isHorizontalSeeking = false
                seekTimeAccumulator = 0L
                velocityTracker?.recycle()
                velocityTracker = VelocityTracker.obtain().apply { addMovement(event) }
                startSeekIfNeeded()
            }
            MotionEvent.ACTION_MOVE -> {
                velocityTracker?.addMovement(event)
                handleMove(event)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                handleGestureEnd(event)
            }
        }
        return true
    }

    private fun handleMove(event: MotionEvent) {
        val dx = event.x - startX
        val dy = event.y - startY
        if (dragMode == DragMode.NONE) {
            if (swipeAnimating) return
            if (abs(dx) > touchSlop || abs(dy) > touchSlop) {
                when {
                    isZoomed -> {
                        beginZoomPan()
                        dragMode = DragMode.ZOOM_PAN
                    }
                    abs(dx) > abs(dy) && appPreferences.exoPlayerAllowHorizontalGesture -> {
                        dragMode = DragMode.HORIZONTAL
                        isHorizontalSeeking = true
                        binding.seekOverlayLayout.isVisible = true
                    }
                    beginVerticalDrag(dy) -> {
                        dragMode = DragMode.VERTICAL
                    }
                    else -> return
                }
            } else {
                return
            }
        }
        when (dragMode) {
            DragMode.HORIZONTAL -> updateHorizontalSeek(dx)
            DragMode.VERTICAL -> if (!swipeCommitted) updateVerticalDrag(dy)
            DragMode.ZOOM_PAN -> updateZoomPan(dx, dy)
            DragMode.NONE -> Unit
        }
    }

    private fun handleGestureEnd(event: MotionEvent) {
        if (isPressingSpeedUp) {
            isPressingSpeedUp = false
            fragment.onPressSpeedUp(false)
        }
        val tracker = velocityTracker
        tracker?.computeCurrentVelocity(VELOCITY_UNITS)
        val yVelocity = tracker?.yVelocity ?: 0f
        when (dragMode) {
            DragMode.HORIZONTAL -> finishHorizontalSeek(event.actionMasked == MotionEvent.ACTION_UP)
            DragMode.VERTICAL -> {
                if (!swipeCommitted) {
                    finishVerticalDrag(event.actionMasked == MotionEvent.ACTION_UP, event.y - startY, yVelocity)
                }
            }
            DragMode.ZOOM_PAN, DragMode.NONE -> Unit
        }
        tracker?.recycle()
        velocityTracker = null
        dragMode = DragMode.NONE
        swipeCommitted = false
        isHorizontalSeeking = false
        seekTimeAccumulator = 0L
    }

    // endregion

    // region Horizontal seek

    private fun startSeekIfNeeded() {
        val player = viewModel.playerOrNull ?: return
        seekStartPosition = player.currentPosition
        mediaDuration = player.duration.coerceAtLeast(0L)
    }

    private fun updateHorizontalSeek(dx: Float) {
        val rawDelta = (dx * 1000 / HORIZONTAL_SWIPE_DISTANCE_PER_SECOND).toLong()
        val currentSeconds = abs(rawDelta / 1000f)
        val acceleration = 1f + (currentSeconds / 30f) * (SEEK_ACCELERATION_FACTOR - 1f)
        seekTimeAccumulator = (rawDelta * acceleration).toLong().let { value ->
            val minSeek = -seekStartPosition
            val maxSeek = if (mediaDuration > 0) mediaDuration - seekStartPosition else Long.MAX_VALUE
            value.coerceIn(minSeek, maxSeek)
        }
        val totalSeconds = abs(seekTimeAccumulator / 1000)
        val timeFormatted = String.format(Locale.US, "%02d:%02d", totalSeconds / 60, totalSeconds % 60)
        binding.seekOverlayText.text = if (seekTimeAccumulator >= 0) "+$timeFormatted" else "-$timeFormatted"
        val targetPosition = (seekStartPosition + seekTimeAccumulator).coerceIn(0L, mediaDuration)
        binding.seekPositionText.text = "${formatTime(targetPosition)} / ${formatTime(mediaDuration)}"
        binding.seekOverlayProgress.max = SEEK_MAX
        if (mediaDuration > 0) {
            binding.seekOverlayProgress.progress = (targetPosition * SEEK_MAX / mediaDuration).toInt()
        }
        binding.seekOverlayImage.setImageResource(
            if (seekTimeAccumulator >= 0) R.drawable.ic_fast_forward_black_32dp else R.drawable.ic_rewind_black_32dp,
        )
        binding.seekOverlayLayout.isVisible = true
    }

    private fun finishHorizontalSeek(apply: Boolean) {
        if (apply && seekTimeAccumulator != 0L) {
            viewModel.seekByOffset(seekTimeAccumulator)
            binding.seekOverlayLayout.removeCallbacks(hideSeekOverlayAction)
            handler.postDelayed(hideSeekOverlayAction, 250L)
        } else {
            hideSeekOverlayAction.run()
        }
    }

    // endregion

    // region Vertical paging

    private fun resetPageVisuals() {
        swipeAnimating = false
        swipeCommitted = false
        swipeTargetIndex = -1
        swipeProgress = 0f
        swipeGeneration++
        pageViews().forEach { view ->
            view.animate().cancel()
            view.translationY = 0f
            view.alpha = 1f
        }
        val card = overlay.shortSwipeCard
        card.animate().cancel()
        card.isVisible = false
        card.translationY = 0f
        card.alpha = 1f
    }

    private fun preparePageForDrag() {
        pageViews().forEach { view ->
            view.animate().cancel()
            view.translationY = 0f
            view.alpha = 1f
        }
        overlay.shortSwipeCard.animate().cancel()
        overlay.shortSwipeCard.alpha = 1f
        if (readyItemId == targetItemId && viewModel.playerState.value == Player.STATE_READY) {
            overlay.shortPlaceholderCard.isVisible = false
        }
    }

    private fun pageViews(): List<View> = listOf(
        binding.playerView,
        overlay.shortPlaceholderCard,
        overlay.shortBottomCard,
        overlay.shortStateCard,
    )

    private fun applyPageDrag(translationY: Float, alpha: Float) {
        pageViews().forEach { view ->
            view.translationY = translationY
            view.alpha = alpha
        }
    }

    private fun animatePageViews(translationY: Float, alpha: Float, duration: Long) {
        pageViews().forEach { view ->
            view.animate().cancel()
            view.animate()
                .translationY(translationY)
                .alpha(alpha)
                .setDuration(duration)
                .setInterpolator(DecelerateInterpolator())
                .start()
        }
    }

    private fun beginVerticalDrag(dy: Float): Boolean {
        if (items.isEmpty() || swipeAnimating) return false
        val next = dy < 0
        val targetIndex = if (next) nextIndex() else previousIndex()
        if (targetIndex == null) {
            if (next) maybeLoadMore()
            return false
        }
        val targetItem = items.getOrNull(targetIndex) ?: return false
        if (targetIndex == currentIndex) return false
        val height = overlay.shortRoot.height.toFloat()
        if (height <= 0f) return false
        resetZoom()
        swipeDirectionNext = next
        swipeTargetIndex = targetIndex
        swipeCommitted = false
        swipeProgress = 0f
        swipeBaseTranslation = if (next) height else -height
        preparePageForDrag()
        overlay.shortSwipeTitle.text = itemTitle(targetItem)
        overlay.shortSwipeSubtitle.text = source.displayName
        val card = overlay.shortSwipeCard
        card.animate().cancel()
        card.alpha = 1f
        card.translationY = swipeBaseTranslation
        card.isVisible = true
        viewModel.queueManager.prefetchNeighbor(next)
        return true
    }

    private fun nextIndex(): Int? {
        if (items.isEmpty()) return null
        return when {
            currentIndex < items.lastIndex -> currentIndex + 1
            hasMore -> null
            else -> 0
        }
    }

    private fun previousIndex(): Int {
        return if (currentIndex > 0) currentIndex - 1 else items.lastIndex
    }

    private fun swipeFade(progress: Float): Float =
        (progress / SWIPE_FADE_RATIO).coerceIn(0f, 1f) * SWIPE_FADE_AT_THRESHOLD

    private fun updateVerticalDrag(dyRaw: Float) {
        if (swipeTargetIndex < 0 || swipeCommitted) return
        val height = overlay.shortRoot.height.toFloat()
        if (height <= 0f) return
        val dy = if (swipeDirectionNext) dyRaw.coerceIn(-height, 0f) else dyRaw.coerceIn(0f, height)
        val progress = abs(dy) / height
        swipeProgress = progress
        applyPageDrag(dy, 1f - swipeFade(progress))
        overlay.shortSwipeCard.translationY = swipeBaseTranslation + dy
        if (progress >= SWIPE_THRESHOLD_RATIO) {
            commitVerticalDrag(swipeTargetIndex, swipeDirectionNext)
        }
    }

    private fun finishVerticalDrag(apply: Boolean, dyRaw: Float, yVelocity: Float) {
        if (swipeTargetIndex < 0 || swipeAnimating) return
        val height = overlay.shortRoot.height.toFloat()
        if (height <= 0f) {
            resetPageVisuals()
            return
        }
        val dy = if (swipeDirectionNext) dyRaw.coerceIn(-height, 0f) else dyRaw.coerceIn(0f, height)
        val progress = abs(dy) / height
        swipeProgress = progress
        val flingInSwipeDirection = if (swipeDirectionNext) {
            yVelocity <= -SWIPE_FLING_VELOCITY
        } else {
            yVelocity >= SWIPE_FLING_VELOCITY
        }
        if (apply && (progress >= SWIPE_THRESHOLD_RATIO || flingInSwipeDirection)) {
            applyPageDrag(dy, 1f - swipeFade(progress))
            overlay.shortSwipeCard.translationY = swipeBaseTranslation + dy
            commitVerticalDrag(swipeTargetIndex, swipeDirectionNext)
        } else {
            restoreVerticalDrag()
        }
    }

    private fun restoreVerticalDrag() {
        if (swipeTargetIndex < 0) return
        swipeAnimating = true
        val generation = ++swipeGeneration
        val base = swipeBaseTranslation
        val card = overlay.shortSwipeCard
        animatePageViews(0f, 1f, SWIPE_ANIMATION_MS)
        card.animate().cancel()
        card.animate()
            .translationY(base)
            .alpha(1f)
            .setDuration(SWIPE_ANIMATION_MS)
            .setInterpolator(DecelerateInterpolator())
            .withEndAction {
                if (!active || generation != swipeGeneration) return@withEndAction
                pageViews().forEach { view ->
                    view.translationY = 0f
                    view.alpha = 1f
                }
                card.isVisible = false
                card.translationY = 0f
                swipeAnimating = false
                swipeTargetIndex = -1
            }
            .start()
    }

    private fun commitVerticalDrag(targetIndex: Int, next: Boolean) {
        if (swipeCommitted || swipeAnimating) return
        val targetItem = items.getOrNull(targetIndex) ?: return
        swipeCommitted = true
        swipeAnimating = true
        val generation = ++swipeGeneration
        applyFavoriteState(null, false)
        val player = viewModel.playerOrNull
        if (player != null && (player.isPlaying || player.playWhenReady)) {
            viewModel.pause()
        }
        val height = overlay.shortRoot.height.toFloat()
        val pageTarget = if (next) -height else height
        resetZoom()
        currentIndex = targetIndex
        targetItemId = targetItem.id
        readyItemId = null
        updateIndexLabel()
        maybeLoadMore()
        launchSwitch(targetIndex)
        val animationDuration = (SWIPE_ANIMATION_MS * (1f - swipeProgress.coerceIn(0f, 1f)))
            .toLong()
            .coerceIn(SWIPE_ANIMATION_MIN_MS, SWIPE_ANIMATION_MS)
        animatePageViews(pageTarget, 0f, animationDuration)
        val card = overlay.shortSwipeCard
        card.animate().cancel()
        card.animate()
            .translationY(0f)
            .alpha(1f)
            .setDuration(animationDuration)
            .setInterpolator(DecelerateInterpolator())
            .withEndAction {
                if (active && generation == swipeGeneration) onVerticalTransitionEnd(targetItem)
            }
            .start()
    }

    private fun onVerticalTransitionEnd(targetItem: ShortVideoItem) {
        val matchesTarget = targetItemId == targetItem.id
        resetPageVisuals()
        overlay.shortStateCard.isVisible = false
        if (!active || !matchesTarget) return
        val mediaSource = viewModel.mediaSourceOrNull?.takeIf { it.itemId == targetItem.id }
        updateBottomInfo(mediaSource)
        if (readyItemId == targetItem.id && viewModel.playerState.value == Player.STATE_READY) {
            overlay.shortPlaceholderCard.animate().cancel()
            overlay.shortPlaceholderCard.isVisible = false
            overlay.shortPlaceholderCard.alpha = 1f
            updatePlayPauseIcon()
        } else {
            showLoadingPlaceholder(targetItem, mediaSource)
        }
    }

    // endregion

    // region Menus

    private fun showSpeedMenu() {
        val menu = PopupMenu(context, overlay.shortSpeedButton)
        val currentSpeed = viewModel.playerOrNull?.playbackParameters?.speed ?: 1f
        for (step in SPEED_MIN..SPEED_MAX) {
            val speed = step * SPEED_STEP
            menu.menu.add(MENU_SPEED_GROUP, step, Menu.NONE, "${speed}x").isChecked = abs(speed - currentSpeed) < 0.01f
        }
        menu.menu.setGroupCheckable(MENU_SPEED_GROUP, true, true)
        menu.setOnMenuItemClickListener { item: MenuItem ->
            fragment.onSpeedSelected(item.itemId * SPEED_STEP)
            true
        }
        menu.show()
    }

    private fun showSubtitlesMenu() {
        val mediaSource = viewModel.mediaSourceOrNull ?: return
        val menu = PopupMenu(context, overlay.shortSubtitlesButton)
        menu.menu.add(MENU_SUBTITLE_GROUP, -1, Menu.NONE, context.getString(R.string.menu_item_none)).apply {
            isChecked = mediaSource.selectedSubtitleStream == null
        }
        mediaSource.subtitleStreams.forEach { stream ->
            val title = stream.displayTitle ?: "${stream.language} (${stream.codec})"
            menu.menu.add(MENU_SUBTITLE_GROUP, stream.index, Menu.NONE, title).apply {
                isChecked = mediaSource.selectedSubtitleStream === stream
            }
        }
        menu.menu.setGroupCheckable(MENU_SUBTITLE_GROUP, true, true)
        menu.setOnMenuItemClickListener { item: MenuItem ->
            fragment.onSubtitleSelected(item.itemId) {}
            true
        }
        menu.show()
    }

    private fun showAudioMenu() {
        val mediaSource = viewModel.mediaSourceOrNull ?: return
        if (mediaSource.audioStreams.isEmpty()) return
        val menu = PopupMenu(context, overlay.shortAudioButton)
        mediaSource.audioStreams.forEach { stream ->
            val title = stream.displayTitle ?: "${stream.language} (${stream.codec})"
            menu.menu.add(MENU_AUDIO_GROUP, stream.index, Menu.NONE, title).apply {
                isChecked = mediaSource.selectedAudioStream === stream
            }
        }
        menu.menu.setGroupCheckable(MENU_AUDIO_GROUP, true, true)
        menu.setOnMenuItemClickListener { item: MenuItem ->
            fragment.onAudioTrackSelected(item.itemId) {}
            true
        }
        menu.show()
    }

    private fun showMoreMenu() {
        val menu = PopupMenu(context, overlay.shortMoreButton)
        menu.menu.add(MENU_MORE_GROUP, MENU_ITEM_SWITCH_SOURCE, Menu.NONE, R.string.short_video_switch_source)
        menu.menu.add(MENU_MORE_GROUP, MENU_ITEM_NORMAL_MODE, Menu.NONE, R.string.short_video_normal_mode)
        menu.setOnMenuItemClickListener { item: MenuItem ->
            when (item.itemId) {
                MENU_ITEM_SWITCH_SOURCE -> openSourceSheet()
                MENU_ITEM_NORMAL_MODE -> fragment.exitShortVideoMode()
            }
            true
        }
        menu.show()
    }

    // endregion

    // region Source sheet

    private fun openSourceSheet() {
        sheetVisible = true
        overlay.shortSourceSheet.isVisible = true
        selectedSort = source.sort.takeIf { source.isLibrary } ?: selectedSort
        updateSortButtons()
        showLibrariesRoot()
    }

    private fun closeSourceSheet() {
        sheetVisible = false
        sheetJob?.cancel()
        overlay.shortSourceSheet.isVisible = false
    }

    private fun showLibrariesRoot() {
        browseStack.clear()
        overlay.shortSheetBreadcrumb.isVisible = false
        overlay.shortSheetScope.isVisible = false
        overlay.shortSheetList.removeAllViews()
        overlay.shortSheetSummary.text = ""
        overlay.shortSheetPlay.isEnabled = false
        overlay.shortSheetPlay.alpha = DISABLED_ALPHA
        overlay.shortDefaultSwitch.isChecked = false
        currentLevelVideoCount = 0
        sheetJob?.cancel()
        if (libraries.isEmpty()) {
            setSheetLoading(true)
            sheetJob = fragment.viewLifecycleOwner.lifecycleScope.launch {
                val result = runCatching { repository.getLibraries() }
                if (!sheetVisible) return@launch
                setSheetLoading(false)
                result.onSuccess { libs ->
                    libraries = libs
                    renderLibraryRows()
                }.onFailure {
                    addSheetMessage(context.getString(R.string.short_video_error_message))
                }
            }
        } else {
            renderLibraryRows()
        }
    }

    private fun renderLibraryRows() {
        val list = overlay.shortSheetList
        list.removeAllViews()
        libraries.forEach { library ->
            list.addView(
                sheetRow(
                    iconRes = R.drawable.ic_folder_white_24dp,
                    title = library.name,
                    showChevron = true,
                ) {
                    enterLibrary(library)
                },
            )
        }
        list.addView(
            sheetRow(
                iconRes = R.drawable.ic_playlist,
                title = context.getString(R.string.short_video_current_queue),
                showChevron = false,
            ) {
                closeSourceSheet()
                useCurrentQueue()
            },
        )
    }

    private fun enterLibrary(library: ShortVideoLibrary) {
        browseStack.clear()
        browseStack.add(BrowseLevel(library.id, null, library.name))
        selectedSort = source.sort.takeIf { source.isLibrary } ?: selectedSort
        updateSortButtons()
        loadCurrentLevel()
    }

    private fun navigateUpSheet() {
        if (browseStack.size <= 1) {
            showLibrariesRoot()
        } else {
            browseStack.removeAt(browseStack.lastIndex)
            loadCurrentLevel()
        }
    }

    private fun loadCurrentLevel() {
        val level = browseStack.lastOrNull() ?: return showLibrariesRoot()
        overlay.shortSheetBreadcrumb.isVisible = true
        overlay.shortSheetScope.isVisible = true
        overlay.shortSheetPath.text = browseStack.joinToString(" / ") { it.name }
        overlay.shortSheetScopeTitle.text = context.getString(R.string.short_video_scope_title, level.name)
        overlay.shortSheetScopeSubtitle.text = ""
        overlay.shortSheetList.removeAllViews()
        overlay.shortSheetSummary.text = ""
        overlay.shortSheetPlay.isEnabled = false
        overlay.shortSheetPlay.alpha = DISABLED_ALPHA
        currentLevelVideoCount = 0
        val storedDefault = appPreferences.shortVideoDefaultSource
        overlay.shortDefaultSwitch.isChecked = storedDefault != null &&
            storedDefault.libraryId == level.libraryId.toString() &&
            storedDefault.folderId == level.folderId?.toString()

        setSheetLoading(true)
        sheetJob?.cancel()
        sheetJob = fragment.viewLifecycleOwner.lifecycleScope.launch {
            val parentId = level.folderId ?: level.libraryId
            val foldersResult = runCatching { repository.getFolders(parentId) }
            val videosResult = runCatching {
                repository.getVideos(parentId, selectedSort, 0, 1)
            }
            if (!sheetVisible) return@launch
            setSheetLoading(false)
            val list = overlay.shortSheetList
            list.removeAllViews()
            foldersResult.onSuccess { folders ->
                folders.forEach { folder ->
                    val folderId = folder.id ?: return@forEach
                    list.addView(
                        sheetRow(
                            iconRes = R.drawable.ic_folder_white_24dp,
                            title = folder.name.orEmpty(),
                            showChevron = true,
                        ) {
                            browseStack.add(BrowseLevel(level.libraryId, folderId, folder.name.orEmpty()))
                            loadCurrentLevel()
                        },
                    )
                }
            }.onFailure {
                addSheetMessage(context.getString(R.string.short_video_error_message))
            }
            videosResult.onSuccess { page ->
                currentLevelVideoCount = page.totalCount
                val countText = context.getString(R.string.short_video_scope_subtitle, page.totalCount)
                overlay.shortSheetScopeSubtitle.text = countText
                overlay.shortSheetSummary.text = countText
                overlay.shortSheetPlay.isEnabled = page.totalCount > 0
                overlay.shortSheetPlay.alpha = if (page.totalCount > 0) 1f else DISABLED_ALPHA
            }.onFailure {
                overlay.shortSheetScopeSubtitle.text = context.getString(R.string.short_video_error_title)
                overlay.shortSheetSummary.text = ""
            }
        }
    }

    private fun confirmSheetSource() {
        val level = browseStack.lastOrNull() ?: return
        if (currentLevelVideoCount <= 0) return
        val candidate = ShortVideoSource(
            libraryId = level.libraryId.toString(),
            folderId = level.folderId?.toString(),
            displayName = browseStack.joinToString(" / ") { it.name },
            sort = selectedSort,
        )
        val storedDefault = appPreferences.shortVideoDefaultSource
        if (overlay.shortDefaultSwitch.isChecked) {
            appPreferences.shortVideoDefaultSource = candidate
        } else if (
            storedDefault != null &&
            storedDefault.libraryId == candidate.libraryId &&
            storedDefault.folderId == candidate.folderId
        ) {
            appPreferences.shortVideoDefaultSource = null
        }
        closeSourceSheet()
        loadSource(candidate)
    }

    private fun selectSort(sort: ShortVideoSort) {
        if (selectedSort == sort) return
        selectedSort = sort
        updateSortButtons()
        if (sheetVisible && browseStack.isNotEmpty()) {
            // Re-count is unnecessary; only the playback order changes.
            updateSortButtons()
        }
    }

    private fun updateSortButtons() {
        setSortButtonState(overlay.shortSortRecent, selectedSort == ShortVideoSort.RECENT)
        setSortButtonState(overlay.shortSortRandom, selectedSort == ShortVideoSort.RANDOM)
        setSortButtonState(overlay.shortSortName, selectedSort == ShortVideoSort.NAME)
    }

    private fun setSortButtonState(button: ImageButton, selected: Boolean) {
        val color = ContextCompat.getColor(
            context,
            if (selected) R.color.jellyfin_accent else android.R.color.white,
        )
        button.setColorFilter(if (selected) color else Color.argb(150, 255, 255, 255))
    }

    private fun setSheetLoading(loading: Boolean) {
        overlay.shortSheetProgress.isVisible = loading
    }

    private fun addSheetMessage(message: String) {
        val textView = TextView(context).apply {
            text = message
            setTextColor(Color.WHITE)
            textSize = 13f
            gravity = Gravity.CENTER
            setPadding(0, resources.dip(16), 0, resources.dip(16))
        }
        overlay.shortSheetList.addView(textView)
    }

    private fun sheetRow(
        iconRes: Int,
        title: String,
        showChevron: Boolean,
        onClick: () -> Unit,
    ): View {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundResource(R.drawable.short_video_row_bg)
            isClickable = true
            isFocusable = true
            setPadding(resources.dip(10), resources.dip(10), resources.dip(10), resources.dip(10))
            setOnClickListener { onClick() }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = resources.dip(6)
            }
        }
        row.addView(
            ImageView(context).apply {
                setImageResource(iconRes)
                scaleType = ImageView.ScaleType.FIT_CENTER
                layoutParams = LinearLayout.LayoutParams(resources.dip(22), resources.dip(22))
            },
        )
        row.addView(
            TextView(context).apply {
                text = title
                setTextColor(Color.WHITE)
                textSize = 14f
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = resources.dip(10)
                }
            },
        )
        if (showChevron) {
            row.addView(
                ImageView(context).apply {
                    setImageResource(R.drawable.ic_chevron_right_white_24dp)
                    layoutParams = LinearLayout.LayoutParams(resources.dip(20), resources.dip(20))
                },
            )
        }
        return row
    }

    // endregion

    companion object {
        private const val PAGE_SIZE = 20
        private const val PAGE_LOAD_THRESHOLD = 3
        private const val SEEK_MAX = 1000
        private const val DOUBLE_TAP_ZOOM = 3f
        private const val ZOOM_ANIMATION_MS = 180L
        private const val PLACEHOLDER_FADE_MS = 180L
        private const val SWIPE_ANIMATION_MS = 200L
        private const val SWIPE_ANIMATION_MIN_MS = 120L
        private const val SWIPE_THRESHOLD_RATIO = 0.1f
        private const val SWIPE_FADE_RATIO = 0.18f
        private const val SWIPE_FADE_AT_THRESHOLD = 0.7f
        private const val SWIPE_FLING_VELOCITY = 1200f
        private const val VELOCITY_UNITS = 1000
        private const val PROGRESS_UPDATE_INTERVAL_MS = 500L
        private const val DISABLED_ALPHA = 0.4f
        private const val HORIZONTAL_SWIPE_DISTANCE_PER_SECOND = 20
        private const val SEEK_ACCELERATION_FACTOR = 5.0f
        private const val SPEED_STEP = 0.25f
        private const val SPEED_MIN = 2
        private const val SPEED_MAX = 8
        private const val MENU_SPEED_GROUP = 1
        private const val MENU_SUBTITLE_GROUP = 2
        private const val MENU_AUDIO_GROUP = 3
        private const val MENU_MORE_GROUP = 4
        private const val MENU_ITEM_SWITCH_SOURCE = 1
        private const val MENU_ITEM_NORMAL_MODE = 2
        private val RESIZE_MODES = listOf(
            AspectRatioFrameLayout.RESIZE_MODE_FIT,
            AspectRatioFrameLayout.RESIZE_MODE_ZOOM,
            AspectRatioFrameLayout.RESIZE_MODE_FILL,
        )
        private val RESIZE_ICONS = listOf(
            R.drawable.ic_fit_white_24dp,
            R.drawable.ic_crop_white_24dp,
            R.drawable.ic_stretch_white_24dp,
        )
        private val RESIZE_DESCRIPTIONS = listOf(
            R.string.short_video_aspect_fit,
            R.string.short_video_aspect_zoom,
            R.string.short_video_aspect_stretch,
        )
    }
}
