package com.github.sneal4you.translate4you

import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.TypedValue
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import com.aliucord.fragments.SelectDialog
import com.aliucord.fragments.SettingsPage
import com.aliucord.utils.DimenUtils
import com.aliucord.views.TextInput
import com.lytefast.flexinput.R
import java.text.Collator
import java.util.Locale

class Translate4youSettings(private val plugin: Translate4youMobile) : SettingsPage() {
    private var myLanguageSubtitle: TextView? = null
    private var fallbackSubtitle: TextView? = null
    private var serviceSubtitle: TextView? = null
    private var serviceOptions: LinearLayout? = null

    override fun onViewBound(view: View) {
        super.onViewBound(view)
        setActionBarTitle("Translate4you Mobile")
        setActionBarSubtitle("Traducción de conversaciones")

        section("Idiomas")
        myLanguageSubtitle = action("Mi idioma", Languages.label(plugin.myLanguage)) {
            pickLanguage("Mi idioma", plugin.myLanguage) { code ->
                plugin.myLanguage = code
                myLanguageSubtitle?.text = Languages.label(code)
            }
        }
        note(linearLayout, "Las conversaciones en tu idioma no se traducen. Las demás se ven traducidas a él y lo que envías sale en el idioma de la conversación.")
        fallbackSubtitle = action("Idioma por defecto", Languages.label(plugin.fallbackLanguage)) {
            pickLanguage("Idioma por defecto", plugin.fallbackLanguage) { code ->
                plugin.fallbackLanguage = code
                fallbackSubtitle?.text = Languages.label(code)
            }
        }
        note(linearLayout, "Al que se traduce lo que envías si activas la traducción en un chat cuyo idioma aún no se conoce.")

        divider()
        section("Uso")
        note(
            linearLayout,
            "El botón de traducir de la barra superior de cada chat muestra su idioma: tócalo para activar o desactivar " +
                "la traducción en ese chat y mantenlo pulsado para ver su estado. Toca la etiqueta gris de un mensaje, " +
                "o mantén pulsado el mensaje y elige Traducir, para cambiar entre el original y la traducción.",
        )

        divider()
        section("Servicio de traducción")
        serviceSubtitle = action("Servicio", serviceName(plugin.serviceId)) { pickService() }
        serviceOptions = LinearLayout(requireContext()).apply { orientation = LinearLayout.VERTICAL }
        add(serviceOptions!!)
        showServiceOptions()
    }

    private fun serviceName(id: String) = services.firstOrNull { it.first == id }?.second ?: services[0].second

    private fun pickService() {
        val current = plugin.serviceId
        SelectDialog().apply {
            title = "Servicio de traducción"
            items = services.map { (id, name) -> if (id == current) "$name ✓" else name }.toTypedArray()
            onResultListener = { which ->
                plugin.serviceId = services[which].first
                serviceSubtitle?.text = services[which].second
                showServiceOptions()
            }
        }.show(parentFragmentManager, "TranslateService")
    }

    /** Shows only the fields the selected service uses. */
    private fun showServiceOptions() {
        val container = serviceOptions ?: return
        container.removeAllViews()
        when (plugin.serviceId) {
            Translate4youMobile.SERVICE_DEEPL -> {
                note(container, "Tu clave está en tu cuenta de DeepL, en API Keys & Limits.")
                input(container, "Clave de la API de DeepL", plugin.deeplKey, InputType.TYPE_TEXT_VARIATION_PASSWORD) {
                    plugin.deeplKey = it
                }
            }

            Translate4youMobile.SERVICE_LIBRE -> {
                note(container, "Cualquier servidor compatible con LibreTranslate, como https://libretranslate.com/translate.")
                input(container, "Dirección de la API", plugin.apiUrl, InputType.TYPE_TEXT_VARIATION_URI) { plugin.apiUrl = it }
                input(container, "Clave de la API (opcional)", plugin.apiKey, InputType.TYPE_TEXT_VARIATION_PASSWORD) {
                    plugin.apiKey = it
                }
            }

            else -> note(container, "Gratis y sin clave.")
        }
    }

    private fun pickLanguage(dialogTitle: String, current: String, onPick: (String) -> Unit) {
        val collator = Collator.getInstance(Locale("es"))
        val languages = Languages.all.map { it.first }.sortedWith { a, b -> collator.compare(Languages.label(a), Languages.label(b)) }
        // Aliucord's SelectDialog is built from Discord's themed dialog, unlike a plain AlertDialog.
        SelectDialog().apply {
            title = dialogTitle
            items = languages.map { code ->
                val label = Languages.label(code)
                if (code == current) "$label ✓" else label
            }.toTypedArray()
            onResultListener = { which -> onPick(languages[which]) }
        }.show(parentFragmentManager, "TranslateLanguage")
    }

    private fun input(parent: LinearLayout, hint: String, value: String, variation: Int, onChange: (String) -> Unit) {
        val input = TextInput(requireContext(), hint, value)
        input.editText.apply {
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_TEXT or variation
            addTextChangedListener(
                object : TextWatcher {
                    override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}

                    override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}

                    override fun afterTextChanged(s: Editable?) = onChange(s?.toString().orEmpty())
                },
            )
        }
        parent.addView(
            input,
            LinearLayout.LayoutParams(-1, -2).apply {
                setMargins(DimenUtils.dpToPx(16), 0, DimenUtils.dpToPx(16), DimenUtils.dpToPx(8))
            },
        )
    }

    private fun section(title: String) {
        add(
            TextView(requireContext(), null, 0, R.i.UiKit_Settings_Item_Header).apply {
                text = title
                setPaddingRelative(paddingStart, paddingTop, paddingEnd, 0)
            },
        )
    }

    private fun note(parent: LinearLayout, text: String) {
        parent.addView(
            TextView(requireContext(), null, 0, R.i.UiKit_Settings_Item_SubText).apply {
                this.text = text
                background = null
                setPaddingRelative(paddingStart, DimenUtils.dpToPx(4), paddingEnd, DimenUtils.dpToPx(8))
            },
            LinearLayout.LayoutParams(-1, -2),
        )
    }

    /** Returns the subtitle view so it can be updated. */
    private fun action(title: String, subtitle: String, action: () -> Unit): TextView {
        val row = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.VERTICAL
            val ripple = TypedValue()
            if (context.theme.resolveAttribute(android.R.attr.selectableItemBackground, ripple, true)) {
                setBackgroundResource(ripple.resourceId)
            }
            isFocusable = true
            setOnClickListener { action() }
        }
        row.addView(
            TextView(requireContext(), null, 0, R.i.UiKit_Settings_Item_Label).apply {
                text = title
                background = null
                setPaddingRelative(paddingStart, DimenUtils.dpToPx(8), paddingEnd, 0)
            },
            LinearLayout.LayoutParams(-1, -2),
        )
        val sub = TextView(requireContext(), null, 0, R.i.UiKit_Settings_Item_SubText).apply {
            text = subtitle
            background = null
            setPadding(DimenUtils.dpToPx(16), 0, DimenUtils.dpToPx(16), DimenUtils.dpToPx(8))
        }
        row.addView(sub, LinearLayout.LayoutParams(-1, -2))
        add(row)
        return sub
    }

    private fun divider() {
        linearLayout.addView(
            View(requireContext(), null, 0, R.i.UiKit_Settings_Divider),
            LinearLayout.LayoutParams(-1, DimenUtils.dpToPx(1)),
        )
    }

    private fun add(view: View) {
        linearLayout.addView(view, LinearLayout.LayoutParams(-1, -2))
    }

    override fun onDestroyView() {
        myLanguageSubtitle = null
        fallbackSubtitle = null
        serviceSubtitle = null
        serviceOptions = null
        super.onDestroyView()
    }

    companion object {
        private val services = listOf(
            Translate4youMobile.SERVICE_GOOGLE to "Google Translate (por defecto)",
            Translate4youMobile.SERVICE_DEEPL to "DeepL",
            Translate4youMobile.SERVICE_LIBRE to "LibreTranslate",
        )
    }
}
