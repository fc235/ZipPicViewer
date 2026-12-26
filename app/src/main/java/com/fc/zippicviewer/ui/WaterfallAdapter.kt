package com.fc.zippicviewer.ui

import android.graphics.Bitmap
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.fc.zippicviewer.R
import com.fc.zippicviewer.databinding.ItemWaterfallGridBinding
import com.fc.zippicviewer.databinding.ItemWaterfallVerticalBinding
import com.fc.zippicviewer.image.ArchiveImageLoader
import com.fc.zippicviewer.model.ImageEntry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

class WaterfallAdapter(
    private val scope: CoroutineScope,
    private val imageLoader: ArchiveImageLoader,
    private val isGridMode: Boolean,
    private val itemWidthPx: Int,
    private val maxDecodeW: Int,
    private val maxDecodeH: Int,
    private val onItemClick: (Int) -> Unit,
    private val onItemLongClick: (() -> Unit)? = null
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    private var entries: List<ImageEntry> = emptyList()
    private var highlightedIndex: Int = 0

    fun submitList(newEntries: List<ImageEntry>, currentHighlight: Int) {
        entries = newEntries
        highlightedIndex = currentHighlight.coerceIn(0, (newEntries.size - 1).coerceAtLeast(0))
        notifyDataSetChanged()
    }

    fun setHighlightedIndex(newIndex: Int) {
        if (!isGridMode) {
            highlightedIndex = newIndex
            return
        }
        if (newIndex == highlightedIndex || newIndex !in entries.indices) return
        val old = highlightedIndex
        highlightedIndex = newIndex
        if (old in entries.indices) notifyItemChanged(old, PAYLOAD_HIGHLIGHT)
        notifyItemChanged(newIndex, PAYLOAD_HIGHLIGHT)
    }

    override fun getItemViewType(position: Int): Int {
        return if (isGridMode) TYPE_GRID else TYPE_VERTICAL
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return if (viewType == TYPE_GRID) {
            GridHolder(ItemWaterfallGridBinding.inflate(inflater, parent, false))
        } else {
            VerticalHolder(ItemWaterfallVerticalBinding.inflate(inflater, parent, false))
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        val entry = entries[position]
        when (holder) {
            is GridHolder -> holder.bind(entry, position, position == highlightedIndex)
            is VerticalHolder -> holder.bind(entry)
        }
    }

    override fun onBindViewHolder(
        holder: RecyclerView.ViewHolder,
        position: Int,
        payloads: MutableList<Any>
    ) {
        if (holder is GridHolder && payloads.contains(PAYLOAD_HIGHLIGHT)) {
            holder.updateHighlight(position == highlightedIndex)
        } else {
            super.onBindViewHolder(holder, position, payloads)
        }
    }

    override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
        super.onViewRecycled(holder)
        when (holder) {
            is GridHolder -> holder.cancelLoad()
            is VerticalHolder -> holder.cancelLoad()
        }
    }

    override fun getItemCount(): Int = entries.size

    private fun computeHeightPx(aspectRatio: Float?, minRatio: Float, maxRatio: Float, defaultRatio: Float): Int {
        val ratio = (aspectRatio ?: defaultRatio).coerceIn(minRatio, maxRatio)
        return (itemWidthPx / ratio).roundToInt().coerceAtLeast(120)
    }

    inner class GridHolder(
        private val binding: ItemWaterfallGridBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        private var loadJob: Job? = null
        private var boundEntryId: String? = null

        init {
            binding.waterfallCard.setOnClickListener {
                val pos = bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION) {
                    onItemClick(pos)
                }
            }
            binding.waterfallCard.setOnLongClickListener {
                onItemLongClick?.invoke()
                true
            }
        }

        fun bind(entry: ImageEntry, position: Int, isHighlighted: Boolean) {
            loadJob?.cancel()
            boundEntryId = entry.id
            binding.tvWfBadge.text = (position + 1).toString()
            updateHighlight(isHighlighted)

            val knownRatio = imageLoader.getCachedAspectRatio(entry.id)
            applyImageHeight(computeHeightPx(knownRatio, MIN_GRID_RATIO, MAX_GRID_RATIO, DEFAULT_GRID_RATIO))

            val cached = imageLoader.getCachedWaterfall(entry.id) ?: imageLoader.getCachedFull(entry.id)
            if (cached != null) {
                binding.wfProgress.visibility = View.GONE
                applyBitmapWithHeight(cached)
                return
            }

            val thumb = imageLoader.getCachedThumb(entry.id)
            if (thumb != null) {
                binding.ivWaterfall.setImageBitmap(thumb)
            } else {
                binding.ivWaterfall.setImageDrawable(null)
            }
            binding.wfProgress.visibility = View.VISIBLE

            val reqW = itemWidthPx.coerceIn(360, 960)
            val reqH = (reqW * 2.2f).roundToInt()
            loadJob = scope.launch {
                val bitmap = imageLoader.loadWaterfall(entry, reqW, reqH)
                if (boundEntryId != entry.id) return@launch
                binding.wfProgress.visibility = View.GONE
                if (bitmap != null) {
                    applyBitmapWithHeight(bitmap)
                } else {
                    binding.ivWaterfall.setImageResource(R.drawable.ic_broken_image)
                }
            }
        }

        private fun applyBitmapWithHeight(bitmap: Bitmap) {
            val ratio = if (bitmap.height > 0) bitmap.width.toFloat() / bitmap.height.toFloat() else DEFAULT_GRID_RATIO
            applyImageHeight(computeHeightPx(ratio, MIN_GRID_RATIO, MAX_GRID_RATIO, DEFAULT_GRID_RATIO))
            binding.ivWaterfall.setImageBitmap(bitmap)
        }

        private fun applyImageHeight(heightPx: Int) {
            val lp = binding.ivWaterfall.layoutParams
            if (lp.height != heightPx) {
                lp.height = heightPx
                binding.ivWaterfall.layoutParams = lp
            }
        }

        fun updateHighlight(isHighlighted: Boolean) {
            val ctx = binding.root.context
            val density = ctx.resources.displayMetrics.density
            binding.waterfallCard.strokeColor = ContextCompat.getColor(
                ctx,
                if (isHighlighted) R.color.thumb_border_selected else R.color.thumb_border_normal
            )
            binding.waterfallCard.strokeWidth = ((if (isHighlighted) 2.5f else 1f) * density).roundToInt()
        }

        fun cancelLoad() {
            loadJob?.cancel()
            loadJob = null
            boundEntryId = null
            binding.ivWaterfall.setImageDrawable(null)
        }
    }

    inner class VerticalHolder(
        private val binding: ItemWaterfallVerticalBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        private var loadJob: Job? = null
        private var boundEntryId: String? = null

        init {
            binding.root.setOnClickListener {
                val pos = bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION) {
                    onItemClick(pos)
                }
            }
        }

        fun bind(entry: ImageEntry) {
            loadJob?.cancel()
            boundEntryId = entry.id
            binding.tvVerticalError.visibility = View.GONE

            val knownRatio = imageLoader.getCachedAspectRatio(entry.id)
            applyImageHeight(computeHeightPx(knownRatio, MIN_VERTICAL_RATIO, MAX_VERTICAL_RATIO, DEFAULT_VERTICAL_RATIO))

            val cached = imageLoader.getCachedFull(entry.id)
            if (cached != null) {
                binding.verticalProgress.visibility = View.GONE
                applyBitmapWithHeight(cached)
                return
            }

            val fallback = imageLoader.getCachedWaterfall(entry.id) ?: imageLoader.getCachedThumb(entry.id)
            if (fallback != null) {
                binding.ivVertical.setImageBitmap(fallback)
            } else {
                binding.ivVertical.setImageDrawable(null)
            }
            binding.verticalProgress.visibility = View.VISIBLE

            loadJob = scope.launch {
                val bitmap = imageLoader.loadFull(entry, maxDecodeW, maxDecodeH)
                if (boundEntryId != entry.id) return@launch
                binding.verticalProgress.visibility = View.GONE
                if (bitmap != null) {
                    binding.tvVerticalError.visibility = View.GONE
                    applyBitmapWithHeight(bitmap)
                } else {
                    binding.ivVertical.setImageDrawable(null)
                    binding.tvVerticalError.visibility = View.VISIBLE
                }
            }
        }

        private fun applyBitmapWithHeight(bitmap: Bitmap) {
            val ratio = if (bitmap.height > 0) bitmap.width.toFloat() / bitmap.height.toFloat() else DEFAULT_VERTICAL_RATIO
            applyImageHeight(computeHeightPx(ratio, MIN_VERTICAL_RATIO, MAX_VERTICAL_RATIO, DEFAULT_VERTICAL_RATIO))
            binding.ivVertical.setImageBitmap(bitmap)
        }

        private fun applyImageHeight(heightPx: Int) {
            val lp = binding.ivVertical.layoutParams
            if (lp.height != heightPx) {
                lp.height = heightPx
                binding.ivVertical.layoutParams = lp
            }
        }

        fun cancelLoad() {
            loadJob?.cancel()
            loadJob = null
            boundEntryId = null
            binding.ivVertical.setImageDrawable(null)
        }
    }

    companion object {
        private const val TYPE_GRID = 1
        private const val TYPE_VERTICAL = 2
        private const val PAYLOAD_HIGHLIGHT = "highlight"

        private const val DEFAULT_GRID_RATIO = 0.75f
        private const val MIN_GRID_RATIO = 0.45f
        private const val MAX_GRID_RATIO = 2.2f

        private const val DEFAULT_VERTICAL_RATIO = 0.72f
        private const val MIN_VERTICAL_RATIO = 0.15f
        private const val MAX_VERTICAL_RATIO = 5.0f
    }
}
