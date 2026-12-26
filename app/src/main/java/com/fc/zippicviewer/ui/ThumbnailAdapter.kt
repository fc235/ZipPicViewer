package com.fc.zippicviewer.ui

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.fc.zippicviewer.R
import com.fc.zippicviewer.databinding.ItemThumbnailBinding
import com.fc.zippicviewer.image.ArchiveImageLoader
import com.fc.zippicviewer.model.ImageEntry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

class ThumbnailAdapter(
    private val scope: CoroutineScope,
    private val imageLoader: ArchiveImageLoader,
    private val onThumbClick: (Int) -> Unit
) : RecyclerView.Adapter<ThumbnailAdapter.ThumbHolder>() {

    private var entries: List<ImageEntry> = emptyList()
    private var selectedIndex: Int = 0

    fun submitList(newEntries: List<ImageEntry>, currentSelection: Int) {
        entries = newEntries
        selectedIndex = currentSelection.coerceIn(0, (newEntries.size - 1).coerceAtLeast(0))
        notifyDataSetChanged()
    }

    fun setSelectedIndex(newIndex: Int) {
        if (newIndex == selectedIndex || newIndex !in entries.indices) return
        val old = selectedIndex
        selectedIndex = newIndex
        if (old in entries.indices) {
            notifyItemChanged(old, PAYLOAD_SELECTION)
        }
        notifyItemChanged(newIndex, PAYLOAD_SELECTION)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ThumbHolder {
        val binding = ItemThumbnailBinding.inflate(
            LayoutInflater.from(parent.context), parent, false
        )
        return ThumbHolder(binding)
    }

    override fun onBindViewHolder(holder: ThumbHolder, position: Int) {
        holder.bind(entries[position], position, position == selectedIndex)
    }

    override fun onBindViewHolder(holder: ThumbHolder, position: Int, payloads: MutableList<Any>) {
        if (payloads.contains(PAYLOAD_SELECTION)) {
            holder.updateSelection(position == selectedIndex)
        } else {
            super.onBindViewHolder(holder, position, payloads)
        }
    }

    override fun onViewRecycled(holder: ThumbHolder) {
        super.onViewRecycled(holder)
        holder.cancelLoad()
    }

    override fun getItemCount(): Int = entries.size

    inner class ThumbHolder(
        private val binding: ItemThumbnailBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        private var loadJob: Job? = null
        private var boundEntryId: String? = null

        init {
            binding.root.setOnClickListener {
                val pos = bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION) {
                    onThumbClick(pos)
                }
            }
        }

        fun bind(entry: ImageEntry, position: Int, isSelected: Boolean) {
            loadJob?.cancel()
            boundEntryId = entry.id
            binding.tvThumbIndex.text = (position + 1).toString()
            updateSelection(isSelected)

            val cached = imageLoader.getCachedThumb(entry.id)
            if (cached != null) {
                binding.ivThumb.setImageBitmap(cached)
                return
            }

            binding.ivThumb.setImageDrawable(null)
            loadJob = scope.launch {
                val thumb = imageLoader.loadThumbnail(entry, THUMB_REQ_W, THUMB_REQ_H)
                if (boundEntryId != entry.id) return@launch
                if (thumb != null) {
                    binding.ivThumb.setImageBitmap(thumb)
                } else {
                    binding.ivThumb.setImageResource(R.drawable.ic_broken_image)
                }
            }
        }

        fun updateSelection(isSelected: Boolean) {
            binding.thumbBorder.setBackgroundResource(
                if (isSelected) R.drawable.bg_thumb_selected else R.drawable.bg_thumb_normal
            )
            binding.tvThumbIndex.visibility = if (isSelected) android.view.View.VISIBLE else android.view.View.GONE
            val targetScale = if (isSelected) 1.06f else 0.96f
            val targetAlpha = if (isSelected) 1.0f else 0.72f
            binding.thumbContainer.animate()
                .scaleX(targetScale)
                .scaleY(targetScale)
                .alpha(targetAlpha)
                .setDuration(140L)
                .start()
        }

        fun cancelLoad() {
            loadJob?.cancel()
            loadJob = null
            boundEntryId = null
            binding.ivThumb.setImageDrawable(null)
        }
    }

    companion object {
        private const val PAYLOAD_SELECTION = "selection"
        private const val THUMB_REQ_W = 180
        private const val THUMB_REQ_H = 240
    }
}
