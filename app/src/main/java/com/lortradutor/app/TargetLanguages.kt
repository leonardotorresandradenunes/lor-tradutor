package com.lortradutor.app

import android.content.Context
import com.google.android.material.textfield.MaterialAutoCompleteTextView
import java.util.Locale

object TargetLanguages {

    private val CODES = listOf(
        "pt", "en", "es", "fr", "de", "it", "ja", "ko", "zh-CN", "zh-TW", "ru", "ar", "hi",
        "nl", "pl", "tr", "uk", "sv", "el", "he", "th", "vi", "id"
    )

    /** Liga o seletor de idioma à preferência. A primeira opção segue o idioma do aparelho. */
    fun bind(view: MaterialAutoCompleteTextView, prefs: PrefsManager) {
        val saved = prefs.targetLang
        val codes = listOf("") + (CODES + saved).filter { it.isNotEmpty() }.distinct()
        val labels = codes.map { label(view.context, it) }
        view.bindChoices(labels, codes.indexOf(saved).coerceAtLeast(0)) { prefs.targetLang = codes[it] }
    }

    private fun label(context: Context, code: String): String {
        val display = Locale.getDefault()
        if (code.isEmpty()) {
            return context.getString(R.string.target_device, display.getDisplayLanguage(display))
        }
        return Locale.forLanguageTag(code).getDisplayName(display)
            .replaceFirstChar { it.titlecase(display) }
    }
}

fun MaterialAutoCompleteTextView.bindChoices(
    labels: List<String>,
    selected: Int,
    onChosen: (Int) -> Unit
) {
    setSimpleItems(labels.toTypedArray())
    setText(labels[selected], false)
    setOnItemClickListener { _, _, position, _ -> onChosen(position) }
}
