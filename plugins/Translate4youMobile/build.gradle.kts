version = "1.0.0"
description = "Detecta el idioma de cada chat: si no es el tuyo, ves los mensajes traducidos y lo que envías sale en el idioma del chat."

aliucord {
    changelog.set("""
        # 1.0.0
        * Primera versión de Translate4you Mobile, la versión para móvil de Translate4you (PC). Sustituye a TranslateMessages: borra ese plugin; tus ajustes se copian solos.
        * Cada chat se traduce según su idioma: si está en tu idioma no se toca nada; si no, los mensajes se ven traducidos y lo que envías o editas sale en el idioma del chat.
        * Botón en la barra superior del chat con su idioma: tócalo para activar o desactivar la traducción en ese chat; mantenlo pulsado para ver su estado.
        * Toca la etiqueta gris de un mensaje, o Traducir en su menú, para ver el original o la traducción. Tus mensajes enviados se ven con lo que escribiste.
        * Se mantienen el formato, las menciones, los emojis y los enlaces al traducir. Si no se puede traducir lo que envías, no se envía y el texto se queda en el cuadro.
        * Basado en TranslateMessages de yutaplug.
    """.trimIndent())
}
