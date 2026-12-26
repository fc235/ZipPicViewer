package com.fc.zippicviewer.ui

import android.content.res.ColorStateList
import android.view.View
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.fc.zippicviewer.R
import com.fc.zippicviewer.databinding.ItemRecentArchiveBinding
import com.fc.zippicviewer.model.RecentArchive
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class RecentArchiveAdapter(
    private val onClick: (RecentArchive) -> Unit,
    private val onLongClick: (RecentArchive) -> Unit
) : RecyclerView.Adapter<RecentArchiveAdapter.Holder>() {

    private val items = ArrayList<RecentArchive>()
    private val dateFormat = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())
    private var isPrivateSpaceMode: Boolean = false

    fun submitList(newItems: List<RecentArchive>, isPrivateSpace: Boolean = false) {
        isPrivateSpaceMode = isPrivateSpace
        items.clear()
        items.addAll(newItems)
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val binding = ItemRecentArchiveBinding.inflate(
            LayoutInflater.from(parent.context), parent, false
        )
        return Holder(binding)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val item = items[position]
        val ctx = holder.binding.root.context
        val badgeBg = ContextCompat.getColor(
            ctx,
            if (isPrivateSpaceMode) R.color.private_soft else R.color.accent_soft
        )
        val iconTint = ContextCompat.getColor(
            ctx,
            if (isPrivateSpaceMode) R.color.private_accent else R.color.accent_primary
        )
        holder.binding.iconBadgeContainer.backgroundTintList = ColorStateList.valueOf(badgeBg)
        holder.binding.readingProgress.apply {
            visibility = if (item.imageCount > 0) View.VISIBLE else View.GONE
            max = item.imageCount.coerceAtLeast(1)
            progress = (item.lastPage + 1).coerceIn(1, max)
            progressTintList = ColorStateList.valueOf(iconTint)
        }
        holder.binding.ivArchiveIcon.setColorFilter(iconTint)

        holder.binding.tvArchiveName.text = item.displayName
        val timeText = if (item.lastOpened > 0L) dateFormat.format(Date(item.lastOpened)) else ""
        val alreadyTagged = item.displayName.contains("卷)") ||
            item.displayName.contains("合集") ||
            item.displayName.contains("个压缩包")
        val volumePrefix = if (item.isSplitArchive && !alreadyTagged) "多文件 (${item.volumeCount}) · " else ""
        val progressText = if (item.imageCount > 0) {
            "${volumePrefix}${(item.lastPage + 1).coerceIn(1, item.imageCount)} / ${item.imageCount} 张"
        } else {
            "${volumePrefix}点击浏览"
        }
        holder.binding.tvArchiveMeta.text = if (timeText.isNotEmpty()) {
            "$progressText  ·  $timeText"
        } else {
            progressText
        }

        holder.binding.root.setOnClickListener { onClick(item) }
        holder.binding.root.setOnLongClickListener {
            onLongClick(item)
            true
        }
    }

    override fun getItemCount(): Int = items.size

    class Holder(val binding: ItemRecentArchiveBinding) : RecyclerView.ViewHolder(binding.root)
}
