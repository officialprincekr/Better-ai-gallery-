package com.localmind.app.ui

import android.content.Context
import android.content.res.ColorStateList
import android.text.InputType
import android.view.LayoutInflater
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.localmind.app.R
import com.localmind.app.databinding.BottomSheetSkillsBinding
import com.localmind.app.databinding.ItemSkillBinding
import com.localmind.app.skills.Skill
import com.localmind.app.skills.SkillConnectivity
import com.localmind.app.skills.SkillManager

/**
 * Material 3 bottom sheet displaying built-in and imported custom skills with
 * live offline/online status.
 *
 * Offline skills (including imported GitHub prompt skills) are always active.
 * Online skills and the GitHub import button dim automatically when offline.
 */
object SkillsSheet {

    fun show(
        context: Context,
        skillManager: SkillManager,
        isOnline: Boolean,
        onImportUrl: ((String) -> Unit)? = null,
        onSelectSkill: (Skill) -> Unit,
    ) {
        val inflater = LayoutInflater.from(context)
        val binding = BottomSheetSkillsBinding.inflate(inflater)
        val dialog = BottomSheetDialog(context)
        dialog.setContentView(binding.root)

        val statusText = context.getString(
            if (isOnline) R.string.network_online else R.string.network_offline
        )
        val statusColor = ContextCompat.getColor(
            context,
            if (isOnline) R.color.success else R.color.on_surface_variant,
        )
        val statusBg = ContextCompat.getColor(
            context,
            if (isOnline) R.color.status_offline_bg else R.color.status_disabled_bg,
        )
        binding.tvNetworkStatus.text = statusText
        binding.tvNetworkStatus.setTextColor(statusColor)
        binding.tvNetworkStatus.backgroundTintList = ColorStateList.valueOf(statusBg)

        for (skill in skillManager.allSkills()) {
            val row = ItemSkillBinding.inflate(inflater, binding.skillsContainer, true)
            val available = skillManager.isAvailable(skill, isOnline)
            val isCustom = skillManager.isCustomSkill(skill)

            row.tvSkillName.text = skill.displayName
            row.tvSkillDesc.text = skill.description
            row.tvSkillExample.text = skill.example

            when {
                isCustom -> {
                    row.tvSkillBadge.text = context.getString(R.string.skill_badge_custom)
                    row.tvSkillBadge.setTextColor(ContextCompat.getColor(context, R.color.success))
                    row.tvSkillBadge.backgroundTintList = ColorStateList.valueOf(
                        ContextCompat.getColor(context, R.color.status_offline_bg)
                    )
                }
                skill.connectivity == SkillConnectivity.OFFLINE -> {
                    row.tvSkillBadge.text = context.getString(R.string.skill_badge_offline)
                    row.tvSkillBadge.setTextColor(ContextCompat.getColor(context, R.color.success))
                    row.tvSkillBadge.backgroundTintList = ColorStateList.valueOf(
                        ContextCompat.getColor(context, R.color.status_offline_bg)
                    )
                }
                available -> {
                    row.tvSkillBadge.text = context.getString(R.string.skill_badge_online)
                    row.tvSkillBadge.setTextColor(ContextCompat.getColor(context, R.color.brand))
                    row.tvSkillBadge.backgroundTintList = ColorStateList.valueOf(
                        ContextCompat.getColor(context, R.color.status_online_bg)
                    )
                }
                else -> {
                    row.tvSkillBadge.text = context.getString(R.string.skill_badge_needs_net)
                    row.tvSkillBadge.setTextColor(ContextCompat.getColor(context, R.color.on_surface_variant))
                    row.tvSkillBadge.backgroundTintList = ColorStateList.valueOf(
                        ContextCompat.getColor(context, R.color.status_disabled_bg)
                    )
                }
            }

            row.skillCard.alpha = if (available) 1.0f else 0.48f
            row.skillCard.setOnClickListener {
                if (!available) {
                    Toast.makeText(
                        context,
                        context.getString(R.string.skill_requires_internet, skill.displayName),
                        Toast.LENGTH_SHORT,
                    ).show()
                } else {
                    dialog.dismiss()
                    onSelectSkill(skill)
                }
            }

            if (isCustom) {
                row.skillCard.setOnLongClickListener {
                    MaterialAlertDialogBuilder(context)
                        .setTitle(R.string.skill_delete_title)
                        .setMessage(context.getString(R.string.skill_delete_msg, skill.displayName))
                        .setPositiveButton(android.R.string.ok) { _, _ ->
                            if (skillManager.removeCustomSkill(skill.id)) {
                                Toast.makeText(
                                    context,
                                    context.getString(R.string.skill_delete_ok, skill.displayName),
                                    Toast.LENGTH_SHORT,
                                ).show()
                                dialog.dismiss()
                            }
                        }
                        .setNegativeButton(android.R.string.cancel, null)
                        .show()
                    true
                }
            }
        }

        if (onImportUrl != null) {
            binding.btnImportSkill.alpha = if (isOnline) 1.0f else 0.48f
            binding.btnImportSkill.setOnClickListener {
                if (!isOnline) {
                    Toast.makeText(
                        context,
                        context.getString(R.string.skill_import_needs_net),
                        Toast.LENGTH_SHORT,
                    ).show()
                } else {
                    dialog.dismiss()
                    showImportDialog(context, onImportUrl)
                }
            }
        } else {
            binding.btnImportSkill.visibility = android.view.View.GONE
        }

        dialog.show()
    }

    private fun showImportDialog(context: Context, onImportUrl: (String) -> Unit) {
        val pad = (20 * context.resources.displayMetrics.density).toInt()
        val input = EditText(context).apply {
            hint = context.getString(R.string.skill_import_hint)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setSingleLine(true)
        }
        val container = FrameLayout(context).apply {
            setPadding(pad, pad / 2, pad, 0)
            addView(input)
        }

        MaterialAlertDialogBuilder(context)
            .setTitle(R.string.skill_import_title)
            .setMessage(R.string.skill_import_msg)
            .setView(container)
            .setPositiveButton(R.string.skill_import_action) { _, _ ->
                val url = input.text?.toString().orEmpty().trim()
                if (url.isNotEmpty()) onImportUrl(url)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }
}
