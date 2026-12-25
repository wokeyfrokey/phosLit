package com.phoslit.app.templates

import android.graphics.Color
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.phoslit.app.R
import com.phoslit.app.databinding.ItemPresetBinding
import com.phoslit.app.ui.MotionSpec

class PresetAdapter(
    private val onPresetClick: (template: FilmTemplate, isAlreadyActive: Boolean) -> Unit,
    private val onAddNewClick: () -> Unit
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    private val items = mutableListOf<FilmTemplate>()
    private var activeId: String? = null

    fun submitList(templates: List<FilmTemplate>, selectedId: String?) {
        items.clear()
        items.addAll(templates)
        activeId = selectedId
        notifyDataSetChanged()
    }

    fun setActiveId(selectedId: String?) {
        if (activeId == selectedId) return
        activeId = selectedId
        notifyDataSetChanged()
    }

    override fun getItemCount(): Int = items.size + 1

    override fun getItemViewType(position: Int): Int =
        if (position < items.size) VIEW_TYPE_PRESET else VIEW_TYPE_ADD_NEW

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val binding = ItemPresetBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        MotionSpec.attachPressScale(binding.root)
        return if (viewType == VIEW_TYPE_PRESET) {
            PresetViewHolder(binding)
        } else {
            AddNewViewHolder(binding)
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        // Recycling can strand a mid-release scale animation; rest at rest-state.
        holder.itemView.scaleX = 1f
        holder.itemView.scaleY = 1f
        when (holder) {
            is PresetViewHolder -> {
                val template = items[position]
                holder.bind(template, template.id == activeId)
            }

            is AddNewViewHolder -> holder.bind()
        }
    }

    inner class PresetViewHolder(
        private val binding: ItemPresetBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(template: FilmTemplate, isActive: Boolean) {
            val ctx = binding.root.context
            val icon = PresetIcon.fromKey(template.iconKey)
            binding.tvPresetIcon.text = icon.glyph
            binding.tvPresetName.text = template.name

            val accentColor = runCatching { Color.parseColor(template.accentHex) }
                .getOrElse { ContextCompat.getColor(ctx, R.color.phos_accent_amber) }
            binding.presetAccentBar.visibility = View.VISIBLE
            binding.presetAccentBar.setBackgroundColor(accentColor)
            binding.presetAccentBar.alpha = if (isActive) 1.0f else 0.45f

            binding.presetCardRoot.setBackgroundResource(
                if (isActive) R.drawable.bg_preset_card_active else R.drawable.bg_preset_card
            )
            binding.tvPresetName.setTextColor(
                ContextCompat.getColor(
                    ctx,
                    if (isActive) R.color.phos_text_primary else R.color.phos_text_secondary
                )
            )

            binding.root.setOnClickListener {
                onPresetClick(template, isActive)
            }
        }
    }

    inner class AddNewViewHolder(
        private val binding: ItemPresetBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind() {
            val ctx = binding.root.context
            binding.presetAccentBar.visibility = View.INVISIBLE
            binding.tvPresetIcon.text = "+"
            binding.tvPresetName.text = "NEW"
            binding.presetCardRoot.setBackgroundResource(R.drawable.bg_preset_card)
            binding.tvPresetName.setTextColor(ContextCompat.getColor(ctx, R.color.phos_accent_amber))
            binding.root.setOnClickListener { onAddNewClick() }
        }
    }

    companion object {
        private const val VIEW_TYPE_PRESET = 0
        private const val VIEW_TYPE_ADD_NEW = 1
    }
}
