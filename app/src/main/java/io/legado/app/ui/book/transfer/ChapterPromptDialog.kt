package io.legado.app.ui.book.transfer

import android.content.Context
import android.text.InputType
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.appcompat.app.AlertDialog
import io.legado.app.R
import io.legado.app.help.book.ChapterPrompt
import io.legado.app.help.book.ChapterPromptLibrary

/** Selection is persistent. Copy itself never opens this dialog. */
internal class ChapterPromptDialog(private val context: Context) {
    private val library = ChapterPromptLibrary(context)

    fun show() {
        val prompts = library.entries()
        val labels = listOf(context.getString(R.string.chapter_prompt_none)) + prompts.map { it.name }
        val selected = prompts.indexOfFirst { it.id == library.selectedId() } + 1
        AlertDialog.Builder(context)
            .setTitle(R.string.chapter_prompt_library)
            .setSingleChoiceItems(labels.toTypedArray(), selected) { dialog, index ->
                library.select(prompts.getOrNull(index - 1)?.id)
                dialog.dismiss()
            }
            .setNeutralButton(R.string.chapter_prompt_manage) { _, _ -> manage() }
            .setPositiveButton(R.string.chapter_prompt_add) { _, _ -> edit(null) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun manage() {
        val prompts = library.entries()
        AlertDialog.Builder(context)
            .setTitle(R.string.chapter_prompt_manage)
            .setItems(prompts.map { it.name }.toTypedArray()) { _, index -> edit(prompts[index]) }
            .setPositiveButton(R.string.chapter_prompt_add) { _, _ -> edit(null) }
            .setNegativeButton(R.string.chapter_prompt_back) { _, _ -> show() }
            .show()
    }

    private fun edit(existing: ChapterPrompt?) {
        val padding = (20 * context.resources.displayMetrics.density).toInt()
        val name = EditText(context).apply {
            setSingleLine(true)
            hint = context.getString(R.string.chapter_prompt_name)
            setText(existing?.name.orEmpty())
        }
        val body = EditText(context).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            gravity = android.view.Gravity.TOP
            minLines = 6
            maxLines = 12
            hint = context.getString(R.string.chapter_prompt_body)
            setText(existing?.body.orEmpty())
        }
        val fields = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padding, padding / 2, padding, 0)
            addView(name, LinearLayout.LayoutParams(-1, -2))
            addView(body, LinearLayout.LayoutParams(-1, -2))
        }
        val scroll = ScrollView(context).apply { addView(fields) }
        val builder = AlertDialog.Builder(context)
            .setTitle(if (existing == null) R.string.chapter_prompt_add else R.string.chapter_prompt_edit)
            .setView(scroll)
            .setPositiveButton(R.string.chapter_prompt_save, null)
            .setNegativeButton(android.R.string.cancel) { _, _ -> show() }
        if (existing != null) {
            builder.setNeutralButton(R.string.chapter_prompt_delete) { _, _ ->
                AlertDialog.Builder(context)
                    .setMessage(R.string.chapter_prompt_delete_confirm)
                    .setPositiveButton(R.string.chapter_prompt_delete) { _, _ ->
                        library.remove(existing.id)
                        show()
                    }
                    .setNegativeButton(android.R.string.cancel) { _, _ -> show() }
                    .show()
            }
        }
        val dialog = builder.create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val title = name.text.toString()
                val text = body.text.toString()
                if (title.isBlank()) {
                    name.error = context.getString(R.string.chapter_prompt_required)
                    return@setOnClickListener
                }
                if (text.isBlank()) {
                    body.error = context.getString(R.string.chapter_prompt_required)
                    return@setOnClickListener
                }
                val saved = library.save(existing?.id, title, text)
                if (existing == null) library.select(saved.id)
                dialog.dismiss()
                show()
            }
        }
        dialog.show()
    }
}
