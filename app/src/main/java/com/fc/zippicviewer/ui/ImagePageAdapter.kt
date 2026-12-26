package com.fc.zippicviewer.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.fc.zippicviewer.databinding.ItemImagePageBinding
import com.fc.zippicviewer.image.ArchiveImageLoader
import com.fc.zippicviewer.model.ImageEntry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

class ImagePageAdapter(
    private val scope: CoroutineScope,
    private val imageLoader: ArchiveImageLoader,
    private val maxWidth: Int,
    private val maxHeight: Int,
    private val onSingleTap: () -> Unit
) : RecyclerView.Adapter<ImagePageAdapter.PageHolder>() {

    private var entries: List<ImageEntry> = emptyList()

    fun submitList(newEntries: List<ImageEntry>) {
        entries = newEntries
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PageHolder {
        val binding = ItemImagePageBinding.inflate(
            LayoutInflater.from(parent.context), parent, false
        )
        return PageHolder(binding)
    }

    override fun onBindViewHolder(holder: PageHolder, position: Int) {
        val entry = entries[position]
        holder.bind(entry)
    }

    override fun onViewRecycled(holder: PageHolder) {
        super.onViewRecycled(holder)
        holder.cancelLoad()
    }

    override fun getItemCount(): Int = entries.size

    inner class PageHolder(
        private val binding: ItemImagePageBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        private var loadJob: Job? = null
        private var boundEntryId: String? = null

        init {
            binding.zoomableImage.onSingleTapListener = onSingleTap
            binding.pageError.setOnClickListener { onSingleTap() }
        }

        fun bind(entry: ImageEntry) {
            loadJob?.cancel()
            boundEntryId = entry.id
            binding.pageError.visibility = View.GONE

            val cached = imageLoader.getCachedFull(entry.id)
            if (cached != null) {
                binding.pageProgress.visibility = View.GONE
                binding.zoomableImage.setImageBitmap(cached)
                return
            }

            // Show cached thumbnail as instant low-res preview while full image decodes
            val cachedThumb = imageLoader.getCachedThumb(entry.id)
            if (cachedThumb != null) {
                binding.zoomableImage.setImageBitmap(cachedThumb)
            } else {
                binding.zoomableImage.setImageDrawable(null)
            }
            binding.pageProgress.visibility = View.VISIBLE

            loadJob = scope.launch {
                val bitmap = imageLoader.loadFull(entry, maxWidth, maxHeight)
                if (boundEntryId != entry.id) return@launch
                binding.pageProgress.visibility = View.GONE
                if (bitmap != null) {
                    binding.pageError.visibility = View.GONE
                    binding.zoomableImage.setImageBitmap(bitmap)
                } else {
                    binding.zoomableImage.setImageDrawable(null)
                    binding.pageError.visibility = View.VISIBLE
                }
            }
        }

        fun cancelLoad() {
            loadJob?.cancel()
            loadJob = null
            boundEntryId = null
            binding.zoomableImage.setImageDrawable(null)
        }
    }
}
