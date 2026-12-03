package com.github.sneal4you.translate4you

import com.aliucord.Http
import org.json.JSONObject
import java.net.URLEncoder

/** The translation services. Formatting is kept by [translateProtected]. */
object Translator {
    sealed class Service {
        object Google : Service()

        class DeepL(val key: String) : Service()

        /** Any LibreTranslate-compatible endpoint; the key is optional. */
        class Libre(val url: String, val key: String) : Service()
    }

    private const val TIMEOUT = 8_000

    private fun check(service: Service) {
        when (service) {
            is Service.DeepL -> if (service.key.isEmpty()) throw TranslationException("añade tu clave de DeepL en los ajustes")
            is Service.Libre -> if (service.url.isEmpty()) throw TranslationException("añade la dirección de la API en los ajustes")
            Service.Google -> {}
        }
    }

    /** Translates a whole message, leaving mentions, emojis, timestamps, links, code and formatting alone. */
    fun translate(text: String, target: String, service: Service, source: String = "auto"): Translation {
        check(service)
        return translateProtected(text, source, target, Requester { part, from, to -> request(part, from, to, service) })
    }

    /** One request to the service for a piece of plain text. [source] is a language code or "auto". */
    fun request(text: String, source: String, target: String, service: Service): Translation {
        check(service)
        return when (service) {
            Service.Google -> google(text, source, target)
            is Service.DeepL -> deepL(text, source, target, service.key)
            is Service.Libre -> libreTranslate(text, source, target, service.url, service.key)
        }
    }

    private fun deepL(text: String, source: String, target: String, key: String): Translation {
        // Free-plan keys end in ":fx" and use a separate host. Try the other host if the key is rejected,
        // in case a plan uses a host its key suffix does not suggest.
        val hosts = if (key.endsWith(":fx")) {
            listOf("https://api-free.deepl.com", "https://api.deepl.com")
        } else {
            listOf("https://api.deepl.com", "https://api-free.deepl.com")
        }
        val payload = mutableMapOf<String, Any>("text" to listOf(text), "target_lang" to Languages.deepLTarget(target))
        if (source != "auto") payload["source_lang"] = source.substringBefore('-').uppercase()
        var status = 0
        for (host in hosts) {
            Http.Request("$host/v2/translate", "POST")
                .setRequestTimeout(TIMEOUT)
                .setHeader("Authorization", "DeepL-Auth-Key $key")
                .executeWithJson(payload)
                .use { response ->
                    status = response.statusCode
                    if (response.ok()) {
                        val translation = JSONObject(response.text()).getJSONArray("translations").getJSONObject(0)
                        return Translation(
                            translation.getString("text"),
                            translation.optString("detected_source_language").takeIf { it.isNotEmpty() }?.lowercase()
                                ?: source.takeIf { it != "auto" },
                        )
                    }
                }
            if (status != 403) break
        }
        throw TranslationException(
            when (status) {
                403 -> "DeepL ha rechazado la clave"
                456 -> "se ha agotado el límite de caracteres de DeepL"
                429 -> "demasiadas peticiones, prueba más tarde"
                400 -> "DeepL no admite ${Languages.name(target)}"
                else -> "error $status de DeepL"
            },
        )
    }

    // The same address and public key as the desktop version. The free "translate_a/single" address
    // blocks after a few quick requests, which translating a whole chat makes.
    private fun google(text: String, source: String, target: String): Translation {
        val url = "https://translate-pa.googleapis.com/v1/translate?params.client=gtx&dataTypes=TRANSLATION" +
            "&key=AIzaSyDLEeFI5OtFBwYBIoK_jj5m32rZK5CkCXA" +
            "&query.sourceLanguage=" + URLEncoder.encode(source, "UTF-8") +
            "&query.targetLanguage=" + URLEncoder.encode(target, "UTF-8") +
            "&query.text=" + URLEncoder.encode(text, "UTF-8")
        val body = Http.Request(url).setRequestTimeout(TIMEOUT).execute().use {
            it.assertOk()
            it.text()
        }
        val json = JSONObject(body)
        return Translation(json.getString("translation"), json.optString("sourceLanguage").takeIf { it.isNotEmpty() })
    }

    private fun libreTranslate(text: String, source: String, target: String, apiUrl: String, apiKey: String): Translation {
        val payload = mutableMapOf<String, Any>(
            "q" to text,
            "source" to source,
            "target" to target,
            "format" to "text",
        )
        if (apiKey.isNotEmpty()) payload["api_key"] = apiKey
        val body = Http.Request(apiUrl, "POST").setRequestTimeout(TIMEOUT).executeWithJson(payload).use {
            it.assertOk()
            it.text()
        }
        val json = JSONObject(body)
        return Translation(
            json.getString("translatedText"),
            json.optJSONObject("detectedLanguage")?.optString("language")?.takeIf { it.isNotEmpty() }
                ?: source.takeIf { it != "auto" },
        )
    }
}
