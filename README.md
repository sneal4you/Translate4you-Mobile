# Translate4you Mobile

Plugin de [Aliucord](https://github.com/Aliucord/Aliucord) (Discord para Android 126.21) que traduce conversaciones enteras. Detecta el idioma de cada chat: si es el tuyo no toca nada; si es otro, ves los mensajes traducidos dentro del propio chat y lo que envías o editas sale en el idioma del chat.

Versión para PC (Vencord): [Translate4you](https://github.com/sneal4you/Translate4you).

## Qué hace

- **Detecta el idioma de cada chat** por la mayoría de sus mensajes, sin dejarse engañar por risas, abreviaturas o un texto pegado.
- **Botón en la barra superior del chat** con su idioma (`EN`, `OFF`, `?`): tócalo para activar o desactivar la traducción en ese chat y mantenlo pulsado para ver su estado.
- **Etiqueta gris en cada mensaje traducido**, como `(en → es)`: tócala, o elige *Traducir* en el menú del mensaje, para cambiar entre el original y la traducción. Tus mensajes enviados se ven con lo que escribiste.
- **Lo que envías o editas sale traducido** al idioma del chat. Si la traducción falla, no se envía y el texto se queda en el cuadro.
- **Se respetan el formato, las menciones, los emojis, los enlaces, las marcas de tiempo y el código.**
- Funciona con Google Translate (gratis, sin clave), DeepL y LibreTranslate. `/translate` traduce y envía un mensaje suelto.

En los ajustes del plugin eliges *Mi idioma* (español por defecto) y el *Idioma por defecto* al que enviar en un chat cuyo idioma aún no se conoce.

## Instalar

1. Si tienes TranslateMessages, borra `Aliucord/plugins/TranslateMessages.zip`: si no, se traduciría todo dos veces. Tus ajustes se copian solos.
2. Descarga [Translate4youMobile.zip](https://raw.githubusercontent.com/sneal4you/Translate4you-Mobile/builds/Translate4youMobile.zip) y muévelo a `Almacenamiento interno/Aliucord/plugins/`.
3. Cierra Discord del todo y vuelve a abrirlo.

Las actualizaciones llegan por el Updater de Aliucord.

## Créditos

- Autor: Sneal4you.
- Basado en [TranslateMessages](https://github.com/yutaplug/yutaplugins) de **yutaplug**: los servicios de traducción (Google, DeepL y LibreTranslate), la página de ajustes, el menú del mensaje, el comando `/translate` y la forma de mostrar el texto traducido vienen de su plugin.
