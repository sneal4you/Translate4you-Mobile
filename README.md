# Translate4you Mobile

An [Aliucord](https://github.com/Aliucord/Aliucord) plugin (Discord for Android 126.21) that translates whole conversations. It detects the language of each chat: if it's yours, nothing changes; if it's another one, messages are shown translated right in the chat, and what you send or edit goes out in the chat's language.

Desktop version (Vencord): [Translate4you](https://github.com/sneal4you/Translate4you).

## Features

- **Detects each chat's language** from most of its messages, without being fooled by laughter, abbreviations or a pasted text.
- **A button in the chat's top bar** shows its language (`EN`, `OFF`, `?`): tap it to turn translation on or off for that chat, and long-press it to see its state.
- **A grey tag on each translated message**, like `(en → es)`: tap it, or choose *Traducir* in the message menu, to switch between the original and the translation. Your own sent messages show exactly what you typed.
- **What you send or edit goes out translated** into the chat's language. If the translation fails, nothing is sent and your text stays in the chat box.
- **Formatting, mentions, emojis, links, timestamps and code are kept.**
- Works with Google Translate (free, no key), DeepL and LibreTranslate. `/translate` translates and sends a single message.

In the plugin settings you choose *Mi idioma* (your language, Spanish by default) and *Idioma por defecto*, the language to send in when a chat's language isn't known yet. The plugin's interface is in Spanish.

## Install

1. If you have TranslateMessages, delete `Aliucord/plugins/TranslateMessages.zip`, or everything would be translated twice. Your settings are copied over automatically.
2. Download [Translate4youMobile.zip](https://raw.githubusercontent.com/sneal4you/Translate4you-Mobile/builds/Translate4youMobile.zip) and move it to `Internal storage/Aliucord/plugins/`.
3. Fully close Discord and open it again.

Updates arrive through Aliucord's updater.

## Credits

- Author: Sneal4you.
- Based on [TranslateMessages](https://github.com/yutaplug/yutaplugins) by **yutaplug**: the translation services (Google, DeepL and LibreTranslate), the settings page, the message menu, the `/translate` command and the way translated text is shown come from that plugin.
