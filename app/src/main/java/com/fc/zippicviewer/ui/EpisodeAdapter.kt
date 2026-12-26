package com.fc.zippicviewer.ui

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.fc.zippicviewer.R
import com.fc.zippicviewer.databinding.ItemEpisodeBinding
import com.fc.zippicviewer.image.ArchiveImageLoader
import com.fc.zippicviewer.model.EpisodeGroup
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

class EpisodeAdapter(
    private val scope: CoroutineScope,
    private val imageLoader: ArchiveImageLoader,
    private val onSelectEpisode: (Int) -> Unit,
    private val onJumpInAll: (Int) -> Unit
) : RecyclerView.Adapter<EpisodeAdapter.EpisodeHolder>() {

    private var groups: List<EpisodeGroup> = emptyList()
    private var currentEpisodeIndex: Int = -1
    private var isFilteredMode: Boolean = false

    fun submitList(
        newGroups: List<EpisodeGroup>,
        activeIndex: Int,
        filteredMode: Boolean
    ) {
        groups = newGroups
        currentEpisodeIndex = activeIndex
        isFilteredMode = filteredMode
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): EpisodeHolder {
        val binding = ItemEpisodeBinding.inflate(
            LayoutInflater.from(parent.context), parent, false
        )
        return EpisodeHolder(binding)
    }

    override fun onBindViewHolder(holder: EpisodeHolder, position: Int) {
        holder.bind(groups[position], position == currentEpisodeIndex)
    }

    override fun onViewRecycled(holder: EpisodeHolder) {
        super.onViewRecycled(holder)
        holder.cancelLoad()
    }

    override fun getItemCount(): Int = groups.size

    inner class EpisodeHolder(
        private val binding: ItemEpisodeBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        private var loadJob: Job? = null
        private var boundCoverId: String? = null

        init {
            binding.episodeCard.setOnClickListener {
                val pos = bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION) {
                    onSelectEpisode(pos)
                }
            }
            binding.btnJumpInAll.setOnClickListener {
                val pos = bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION) {
                    onJumpInAll(pos)
                }
            }
        }

        fun bind(group: EpisodeGroup, isCurrent: Boolean) {
            loadJob?.cancel()
            val ctx = binding.root.context

            binding.tvEpisodeTitle.text = group.title
            binding.tvEpisodeTitle.setTextColor(
                ContextCompat.getColor(
                    ctx,
                    if (isCurrent) R.color.accent_primary else R.color.text_primary
                )
            )

            val rangeText = if (group.startIndexInAll == group.endIndexInAll) {
                "第 ${group.startIndexInAll + 1} 页"
            } else {
                "第 ${group.startIndexInAll + 1} - ${group.endIndexInAll + 1} 页"
            }
            val currentTag = when {
                isCurrent && isFilteredMode -> " · 正在本集"
                isCurrent -> " · 当前位置"
                else -> ""
            }
            binding.tvEpisodeMeta.text = "${group.count} 张 · $rangeText$currentTag"

            binding.episodeCard.strokeColor = ContextCompat.getColor(
                ctx,
                if (isCurrent) R.color.accent_primary else R.color.divider
            )
            val strokeDp = if (isCurrent) 1.5f else 1f
            binding.episodeCard.strokeWidth = (strokeDp * ctx.resources.displayMetrics.density).toInt().coerceAtLeast(1)

            val coverEntry = group.entries.firstOrNull()
            boundCoverId = coverEntry?.id
            if (coverEntry == null) {
                binding.ivEpisodeCover.setImageDrawable(null)
                return
            }

            val cached = imageLoader.getCachedThumb(coverEntry.id)
            if (cached != null) {
                binding.ivEpisodeCover.setImageBitmap(cached)
                return
            }

            binding.ivEpisodeCover.setImageDrawable(null)
            loadJob = scope.launch {
                val bmp = imageLoader.loadThumbnail(coverEntry, 160, 220)
                if (boundCoverId != coverEntry.id) return@launch
                if (bmp != null) {
                    binding.ivEpisodeCover.setImageBitmap(bmp)
                }
            }
        }

        fun cancelLoad() {
            loadJob?.cancel()
            loadJob = null
            boundCoverId = null
            binding.ivEpisodeCover.setImageDrawable(null)
        }
    }
}
