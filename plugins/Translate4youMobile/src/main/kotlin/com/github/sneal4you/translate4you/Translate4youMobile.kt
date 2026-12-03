package com.github.sneal4you.translate4you

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.os.Looper
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.widget.Toolbar
import androidx.core.content.ContextCompat
import androidx.core.widget.NestedScrollView
import androidx.core.widget.TextViewCompat
import com.aliucord.PluginManager
import com.aliucord.Utils
import com.aliucord.annotations.AliucordPlugin
import com.aliucord.api.CommandsAPI
import com.aliucord.api.SettingsAPI
import com.aliucord.entities.Plugin
import com.aliucord.patcher.Hook
import com.aliucord.patcher.PreHook
import com.aliucord.utils.DimenUtils
import com.aliucord.utils.ReflectUtils
import com.discord.api.channel.ChannelUtils
import com.discord.api.commands.ApplicationCommandType
import com.discord.api.premium.PremiumTier
import com.discord.databinding.WidgetHomeBinding
import com.discord.models.message.Message
import com.discord.models.user.CoreUser
import com.discord.stores.StoreMessages
import com.discord.stores.StoreMessagesHolder
import com.discord.stores.StoreStream
import com.discord.utilities.color.ColorCompat
import com.discord.utilities.spans.ClickableSpan
import com.discord.utilities.view.text.SimpleDraweeSpanTextView
import com.discord.widgets.chat.MessageContent
import com.discord.widgets.chat.input.ChatInputViewModel
import com.discord.widgets.chat.input.autocomplete.ApplicationCommandChoiceAutocompletable
import com.discord.widgets.chat.input.autocomplete.AutocompleteExtensionsKt
import com.discord.widgets.chat.list.actions.WidgetChatListActions
import com.discord.widgets.chat.list.adapter.WidgetChatListAdapter
import com.discord.widgets.chat.list.adapter.WidgetChatListAdapterItemMessage
import com.discord.widgets.chat.list.entries.MessageEntry
import com.discord.widgets.home.WidgetHome
import com.discord.widgets.home.WidgetHomeHeaderManager
import com.discord.widgets.home.WidgetHomeModel
import com.facebook.drawee.span.DraweeSpanStringBuilder
import com.lytefast.flexinput.R
import de.robv.android.xposed.XC_MethodHook
import org.json.JSONObject
import java.lang.ref.WeakReference
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.Collections
import java.util.IdentityHashMap
import java.util.WeakHashMap
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * Detects the language of each conversation: if it isn't yours, messages are shown translated in the chat itself
 * and what you send goes out in the conversation's language. The decisions are made by [ConversationEngine],
 * shared with the desktop version; this class connects it to Discord.
 *
 * Based on yutaplug's TranslateMessages (https://github.com/yutaplug/yutaplugins): the translation services, the
 * settings page, the message menu, /translate and the way translated text is shown come from it.
 */
@AliucordPlugin
class Translate4youMobile : Plugin() {
    init {
        settingsTab = SettingsTab(Translate4youSettings::class.java, SettingsTab.Type.PAGE).withArgs(this)
    }

    // ---------- Settings ----------

    /** The language you read and write in. Conversations in it aren't translated. */
    var myLanguage: String
        // The language messages were translated into before.
        get() = settings.getString(KEY_MY_LANGUAGE, null) ?: settings.getString(OLD_KEY_TARGET, null) ?: "es"
        set(value) {
            settings.setString(KEY_MY_LANGUAGE, value)
            engine?.reset()
        }

    /** What you send is translated into this in a chat turned on by hand whose language isn't known yet. */
    var fallbackLanguage: String
        get() = settings.getString(KEY_FALLBACK, null) ?: settings.getString(OLD_KEY_OUTGOING, null) ?: "en"
        set(value) {
            settings.setString(KEY_FALLBACK, value)
            engine?.reset()
        }

    /** One of [SERVICE_GOOGLE], [SERVICE_DEEPL] or [SERVICE_LIBRE]. */
    var serviceId: String
        // Before the service picker existed, a filled-in API URL meant LibreTranslate.
        get() = settings.getString(KEY_SERVICE, null) ?: if (apiUrl.isNotEmpty()) SERVICE_LIBRE else SERVICE_GOOGLE
        set(value) {
            settings.setString(KEY_SERVICE, value)
            serviceChanged()
        }

    var apiUrl: String
        get() = settings.getString(KEY_API_URL, "").trim()
        set(value) {
            settings.setString(KEY_API_URL, value.trim())
            serviceChanged()
        }

    var apiKey: String
        get() = settings.getString(KEY_API_KEY, "").trim()
        set(value) {
            settings.setString(KEY_API_KEY, value.trim())
            serviceChanged()
        }

    var deeplKey: String
        get() = settings.getString(KEY_DEEPL_KEY, "").trim()
        set(value) {
            settings.setString(KEY_DEEPL_KEY, value.trim())
            serviceChanged()
        }

    private fun readService(): Translator.Service =
        when (serviceId) {
            SERVICE_DEEPL -> Translator.Service.DeepL(deeplKey)
            SERVICE_LIBRE -> Translator.Service.Libre(apiUrl, apiKey)
            else -> Translator.Service.Google
        }

    // Read by the translation threads, so it isn't read from the settings there.
    @Volatile
    private var service: Translator.Service = Translator.Service.Google

    private fun serviceChanged() {
        service = readService()
        engine?.reset()
    }

    /** Chats turned on or off by hand; the rest follow their detected language. */
    private val modes = HashMap<Long, ChannelMode>()

    private fun loadModes() {
        modes.clear()
        val saved = try {
            JSONObject(settings.getString(KEY_MODES, "{}"))
        } catch (e: Throwable) {
            JSONObject()
        }
        for (key in saved.keys()) {
            val channelId = key.toLongOrNull() ?: continue
            when (saved.optString(key)) {
                "on" -> modes[channelId] = ChannelMode.ON
                "off" -> modes[channelId] = ChannelMode.OFF
            }
        }
    }

    private fun saveModes() {
        val saved = JSONObject()
        for ((channelId, mode) in modes) saved.put(channelId.toString(), if (mode == ChannelMode.ON) "on" else "off")
        settings.setString(KEY_MODES, saved.toString())
    }

    // ---------- Running ----------

    private var engine: ConversationEngine? = null
    private var requests: ThreadPoolExecutor? = null
    private var lines: ThreadPoolExecutor? = null

    @Volatile
    private var running = false

    /** The chat lists (the chat and search results) that show messages. Used on the main thread. */
    private val adapters: MutableSet<WidgetChatListAdapter> = Collections.newSetFromMap(WeakHashMap())

    // Chat box sends being replayed after their translation, which mustn't be held again.
    private val resending: MutableSet<Any> = Collections.newSetFromMap(IdentityHashMap())

    /** Set while Discord renders a message whose text or tag changes. */
    private class Rendering(val view: TextView, val original: String, val message: ChatMessage, val shown: MessageView)

    private val rendering = ThreadLocal<Rendering?>()

    private val buttonId = View.generateViewId()
    private val copyButtonId = View.generateViewId()
    private val headerId = View.generateViewId()
    private var headerToolbar: WeakReference<Toolbar>? = null
    private var headerView: WeakReference<TextView>? = null
    private var headerChannel = 0L

    /** The first time, the settings of TranslateMessages (this plugin's previous name) are kept. */
    private fun migrateSettings() {
        if (settings.getBool(KEY_MIGRATED, false)) return
        settings.setBool(KEY_MIGRATED, true)
        val old = SettingsAPI(OLD_PLUGIN)
        val keys = listOf(KEY_MY_LANGUAGE, OLD_KEY_TARGET, KEY_FALLBACK, OLD_KEY_OUTGOING, KEY_MODES, KEY_SERVICE, KEY_DEEPL_KEY, KEY_API_URL, KEY_API_KEY)
        for (key in keys) {
            if (settings.exists(key) || !old.exists(key)) continue
            try {
                old.getString(key, null)?.let { settings.setString(key, it) }
            } catch (e: Throwable) {
                logger.error("No se ha podido copiar el ajuste $key de $OLD_PLUGIN", e)
            }
        }
    }

    override fun start(context: Context) {
        running = true
        migrateSettings()
        // Both at once would translate everything twice.
        if (PluginManager.plugins.containsKey(OLD_PLUGIN) && PluginManager.isPluginEnabled(OLD_PLUGIN)) {
            Utils.showToast("Translate4you Mobile sustituye a $OLD_PLUGIN: desactívalo o bórralo para no traducir todo dos veces", true)
        }
        service = readService()
        loadModes()
        requests = pool()
        lines = pool()
        engine = ConversationEngine(Host())
        // Loaded before hooking: ART can lose hooks on a class it loads afterwards.
        for (type in arrayOf(ChatInputViewModel::class.java, WidgetHomeHeaderManager::class.java, WidgetChatListActions::class.java)) {
            Class.forName(type.name, true, type.classLoader)
        }
        patchMessages()
        patchMenu()
        patchHeader()
        patchOutgoing()
        patchAutocomplete()
        patchForward()
        registerCommand()
        Utils.mainThread.post { refreshAll() }
    }

    override fun stop(context: Context) {
        running = false
        patcher.unpatchAll()
        commands.unregisterAll()
        requests?.shutdownNow()
        lines?.shutdownNow()
        requests = null
        lines = null
        engine = null
        resending.clear()
        Utils.mainThread.post {
            headerToolbar?.get()?.menu?.removeItem(headerId)
            headerToolbar = null
            headerView = null
            for (adapter in adapters.toList()) adapter.notifyDataSetChanged()
            adapters.clear()
        }
    }

    /** At most four requests at a time, the last asked for first: the messages just shown come before older ones. */
    private fun pool() =
        ThreadPoolExecutor(4, 4, 30, TimeUnit.SECONDS, NewestFirst()).apply { allowCoreThreadTimeOut(true) }

    private class NewestFirst : LinkedBlockingDeque<Runnable>() {
        override fun offer(element: Runnable): Boolean = offerFirst(element)
    }

    // ---------- What the engine gets from Discord ----------

    private var holderField: Field? = null
    private var detachedField: Field? = null

    private fun holder(): StoreMessagesHolder? =
        try {
            val field = holderField ?: StoreMessages::class.java.getDeclaredField("holder").apply { isAccessible = true }
            holderField = field
            field.get(StoreStream.getMessages()) as StoreMessagesHolder?
        } catch (e: Throwable) {
            logger.error("No se pueden leer los mensajes cargados", e)
            null
        }

    private fun chatMessage(message: Message): ChatMessage {
        val author = message.author
        return ChatMessage(
            message.id,
            message.channelId,
            message.type ?: 0,
            message.content.orEmpty(),
            author?.id ?: 0L,
            author != null && CoreUser(author).isBot,
        )
    }

    private inner class Host : EngineHost {
        override val myId: Long
            get() = StoreStream.getUsers().me?.id ?: 0L

        override val myLanguage: String
            get() = this@Translate4youMobile.myLanguage

        override val fallbackLanguage: String
            get() = this@Translate4youMobile.fallbackLanguage

        override fun channelMode(channelId: Long) = modes[channelId] ?: ChannelMode.AUTO

        override fun setChannelMode(channelId: Long, mode: ChannelMode) {
            if (mode == ChannelMode.AUTO) modes.remove(channelId) else modes[channelId] = mode
            saveModes()
        }

        override fun messages(channelId: Long): List<ChatMessage> {
            val holder = holder() ?: return emptyList()
            // The store changes them on its own thread, holding this lock.
            val loaded = synchronized(holder) {
                (holder.getMessagesForChannel(channelId) as Map<*, *>?)?.values?.toList()
            } ?: return emptyList()
            // Only the last ones decide the language.
            return loaded.filterIsInstance<Message>().sortedBy { it.id }.takeLast(SAMPLE_WINDOW).map { chatMessage(it) }
        }

        /** Discord "detaches" a chat when you jump to old messages. */
        override fun isViewingHistory(channelId: Long): Boolean {
            val holder = holder() ?: return false
            return try {
                val field = detachedField ?: StoreMessagesHolder::class.java.getDeclaredField("detachedChannels").apply { isAccessible = true }
                detachedField = field
                synchronized(holder) { (field.get(holder) as Set<*>?)?.contains(channelId) == true }
            } catch (e: Throwable) {
                false
            }
        }

        override fun isDirectMessage(channelId: Long) =
            StoreStream.getChannels().getChannel(channelId)?.let { ChannelUtils.m(it) } ?: false

        override fun maxMessageLength() = if (StoreStream.getUsers().me?.premiumTier == PremiumTier.TIER_2) 4000 else 2000

        override fun request(text: String, source: String, target: String) = Translator.request(text, source, target, service)

        override fun runLines(tasks: List<() -> TranslatedLine>): List<TranslatedLine> {
            val pool = lines
            if (tasks.size < 2 || pool == null) return tasks.map { it() }
            val futures = try {
                pool.invokeAll(tasks.map { task -> Callable { task() } })
            } catch (e: RejectedExecutionException) {
                return tasks.map { it() }
            }
            return futures.map { future ->
                try {
                    future.get()
                } catch (e: ExecutionException) {
                    throw e.cause ?: e
                }
            }
        }

        override fun background(task: () -> Unit) {
            try {
                requests?.execute {
                    try {
                        task()
                    } catch (e: Throwable) {
                        logger.error("Error en una traducción", e)
                    }
                }
            } catch (e: RejectedExecutionException) {
                // Stopped.
            }
        }

        override fun main(task: () -> Unit) {
            Utils.mainThread.post { runOnMain(task) }
        }

        override fun later(delayMillis: Long, task: () -> Unit): () -> Unit {
            val runnable = Runnable { runOnMain(task) }
            Utils.mainThread.postDelayed(runnable, delayMillis)
            return { Utils.mainThread.removeCallbacks(runnable) }
        }

        override fun now() = System.currentTimeMillis()

        override fun languageName(code: String) = Languages.spanishName(code)

        // Never right away: this can be asked for while the chat list is drawing a message.
        override fun refreshMessage(messageId: Long) {
            main { refreshMessages { it.id == messageId } }
        }

        override fun refreshChannel(channelId: Long) {
            main {
                refreshMessages { it.channelId == channelId }
                updateHeader()
            }
        }

        override fun refreshAll() {
            main { this@Translate4youMobile.refreshAll() }
        }

        override fun toast(text: String) = Utils.showToast(text, text.length > 50)

        override fun logError(message: String, error: Throwable) = logger.error(message, error)
    }

    private fun runOnMain(task: () -> Unit) {
        if (!running) return
        try {
            task()
        } catch (e: Throwable) {
            logger.error("Error del traductor", e)
        }
    }

    /** Something the user tapped: a failure is logged and shown instead of closing Discord. */
    private fun safely(action: () -> Unit) {
        try {
            action()
        } catch (e: Throwable) {
            logger.error("Error del traductor", e)
            Utils.showToast("Error del traductor (${e.javaClass.simpleName}): mira el registro de Aliucord", true)
        }
    }

    private fun refreshMessages(matches: (Message) -> Boolean) {
        if (!running) return
        for (adapter in adapters.toList()) {
            val data = adapter.internalData
            for (index in data.indices) {
                val message = (data[index] as? MessageEntry)?.message ?: continue
                if (matches(message)) adapter.notifyItemChanged(index)
            }
        }
    }

    private fun refreshAll() {
        if (!running) return
        for (adapter in adapters.toList()) adapter.notifyDataSetChanged()
        updateHeader()
    }

    // ---------- Messages in the chat ----------

    private fun patchMessages() {
        val processMessageText = WidgetChatListAdapterItemMessage::class.java.getDeclaredMethod(
            "processMessageText",
            SimpleDraweeSpanTextView::class.java,
            MessageEntry::class.java,
        )
        patcher.patch(
            processMessageText,
            PreHook { call ->
                rendering.remove()
                val item = call.thisObject as WidgetChatListAdapterItemMessage
                (item.adapter as? WidgetChatListAdapter)?.let { adapters.add(it) }
                val engine = engine ?: return@PreHook
                val message = (call.args[1] as MessageEntry).message ?: return@PreHook
                val chat = chatMessage(message)
                engine.requestFor(chat)
                val shown = engine.view(chat)
                if (shown.text != null || shown.label != null) {
                    rendering.set(Rendering(call.args[0] as TextView, chat.content, chat, shown))
                }
            },
        )
        patcher.patch(processMessageText, Hook { rendering.remove() })
        // Discord reads the text it draws from here.
        patcher.patch(
            Message::class.java.getDeclaredMethod("getContent"),
            Hook { call ->
                val shown = rendering.get() ?: return@Hook
                val text = shown.shown.text ?: return@Hook
                if (call.result == shown.original) call.result = text
            },
        )
        patcher.patch(
            SimpleDraweeSpanTextView::class.java.getDeclaredMethod("setDraweeSpanStringBuilder", DraweeSpanStringBuilder::class.java),
            PreHook { call ->
                val shown = rendering.get() ?: return@PreHook
                if (call.thisObject !== shown.view) return@PreHook
                val label = shown.shown.label ?: return@PreHook
                appendTag(call.args[0] as DraweeSpanStringBuilder, shown.view, label, shown.message)
            },
        )
    }

    /** "(en → es)" after the text, like Discord's "(edited)"; tapping it switches between original and translation. */
    private fun appendTag(builder: DraweeSpanStringBuilder, view: TextView, label: String, message: ChatMessage) {
        val color = ColorCompat.getThemedColor(view.context, R.b.colorTextMuted)
        builder.append(" ")
        val start = builder.length
        builder.append(label)
        val end = builder.length
        builder.setSpan(RelativeSizeSpan(0.75f), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        builder.setSpan(ForegroundColorSpan(color), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        builder.setSpan(
            ClickableSpan(color, false, null, { safely { engine?.toggleMessage(message) } }),
            start,
            end,
            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
        )
    }

    // ---------- Message menu ----------

    private fun patchMenu() {
        patcher.patch(
            WidgetChatListActions::class.java.getDeclaredMethod("configureUI", WidgetChatListActions.Model::class.java),
            Hook { call -> configureMenu(call.thisObject as WidgetChatListActions, call.args[0] as WidgetChatListActions.Model) },
        )
    }

    private fun configureMenu(actions: WidgetChatListActions, model: WidgetChatListActions.Model) {
        val engine = engine ?: return
        val layout = (actions.view as? NestedScrollView)?.getChildAt(0) as? LinearLayout ?: return
        val message = chatMessage(model.message)
        val existing = layout.findViewById<TextView>(buttonId)
        val existingCopy = layout.findViewById<TextView>(copyButtonId)
        if (!engine.isTranslatable(message)) {
            existing?.visibility = View.GONE
            existingCopy?.visibility = View.GONE
            return
        }
        val shown = engine.view(message)
        val button = existing ?: createMenuItem(layout, buttonId, "ic_locale_24dp", -1)
        button.visibility = View.VISIBLE
        button.text = if (shown.text == null) "Traducir" else "Ver original"
        button.setOnClickListener {
            actions.dismiss()
            safely { engine.toggleMessage(message) }
        }
        configureCopy(actions, layout, existingCopy, message, shown)
    }

    /**
     * While another text is shown, Discord's "Copy Text" is pointed at the message itself and a row below it
     * copies what is shown.
     */
    private fun configureCopy(actions: WidgetChatListActions, layout: LinearLayout, existing: TextView?, message: ChatMessage, shown: MessageView) {
        val copy = layout.findViewById<TextView>(Utils.getResId("dialog_chat_actions_copy", "id"))
        val text = shown.text
        if (text == null || copy == null || copy.visibility != View.VISIBLE) {
            existing?.visibility = View.GONE
            return
        }
        copy.setOnClickListener {
            copyText(message.content)
            actions.dismiss()
        }
        val button = existing ?: createMenuItem(layout, copyButtonId, "ic_copy_24dp", layout.indexOfChild(copy) + 1)
        button.visibility = View.VISIBLE
        // Your own sends show what you typed.
        button.text = if (shown.label?.startsWith("($myLanguage →") == true) "Copiar mi texto" else "Copiar traducción"
        button.setOnClickListener {
            copyText(text)
            actions.dismiss()
        }
    }

    private fun copyText(text: String) {
        Utils.setClipboard(text, text)
        Utils.showToast(Utils.appContext.getString(Utils.getResId("copied_text", "string")))
    }

    private fun createMenuItem(layout: LinearLayout, viewId: Int, iconName: String, index: Int): TextView {
        val copy = layout.findViewById<TextView>(Utils.getResId("dialog_chat_actions_copy", "id"))
        return TextView(layout.context, null, 0, R.i.UiKit_Settings_Item_Icon).apply {
            id = viewId
            val icon = ContextCompat.getDrawable(context, Utils.getResId(iconName, "drawable"))?.mutate()
            setCompoundDrawablesRelativeWithIntrinsicBounds(icon, null, null, null)
            if (copy != null) {
                setTextColor(copy.textColors)
                TextViewCompat.setCompoundDrawableTintList(this, TextViewCompat.getCompoundDrawableTintList(copy))
            }
            layout.addView(this, index)
        }
    }

    // ---------- The chat's button ----------

    private fun patchHeader() {
        // Discord rebuilds the top bar's menu here whenever the chat changes, so the button is added each time.
        patcher.patch(
            WidgetHomeHeaderManager::class.java.getDeclaredMethod(
                "configure",
                WidgetHome::class.java,
                WidgetHomeModel::class.java,
                WidgetHomeBinding::class.java,
            ),
            Hook { call -> configureHeader(call.args[0] as WidgetHome, call.args[1] as WidgetHomeModel) },
        )
    }

    private fun configureHeader(home: WidgetHome, model: WidgetHomeModel) {
        val engine = engine ?: return
        val toolbar = home.toolbar ?: return
        val menu = toolbar.menu ?: return
        headerToolbar = WeakReference(toolbar)
        val channel = model.channel
        var item = menu.findItem(headerId)
        if (channel == null) {
            item?.isVisible = false
            headerChannel = 0L
            return
        }
        if (item == null) {
            item = menu.add(Menu.NONE, headerId, Menu.NONE, "Traducir")
            // Always in the bar: there is hardly ever room for "if room".
            item.setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
            item.actionView = badge(toolbar.context)
        }
        item.isVisible = true
        headerView = WeakReference(item.actionView as TextView)
        headerChannel = channel.k()
        updateHeader()
        engine.detectChannel(headerChannel)
    }

    /** The translate icon with the chat's language next to it, like the desktop chat button. */
    private fun badge(context: Context) =
        TextView(context).apply {
            gravity = Gravity.CENTER
            setTypeface(typeface, Typeface.BOLD)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            compoundDrawablePadding = DimenUtils.dpToPx(2)
            setPadding(DimenUtils.dpToPx(8), 0, DimenUtils.dpToPx(8), 0)
            val icon = ContextCompat.getDrawable(context, Utils.getResId("ic_locale_24dp", "drawable"))?.mutate()
            setCompoundDrawablesRelativeWithIntrinsicBounds(icon, null, null, null)
            val ripple = TypedValue()
            if (context.theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, ripple, true)) {
                setBackgroundResource(ripple.resourceId)
            }
            setOnClickListener {
                val channelId = headerChannel
                if (channelId != 0L) safely { engine?.toggleChannel(channelId) }
            }
            setOnLongClickListener {
                val channelId = headerChannel
                if (channelId != 0L) safely { Utils.showToast(status(channelId), true) }
                true
            }
        }

    private fun updateHeader() {
        val view = headerView?.get() ?: return
        val engine = engine ?: return
        val channelId = headerChannel
        if (channelId == 0L) return
        view.text = engine.badge(channelId)
        val color = if (engine.isActive(channelId)) ACTIVE_COLOR else ColorCompat.getThemedColor(view.context, R.b.colorInteractiveNormal)
        view.setTextColor(color)
        TextViewCompat.setCompoundDrawableTintList(view, ColorStateList.valueOf(color))
        view.contentDescription = status(channelId)
    }

    /** What the desktop button's tooltip says. */
    private fun status(channelId: Long): String {
        val engine = engine ?: return ""
        val target = engine.target(channelId)
        val mode = modes[channelId] ?: ChannelMode.AUTO
        val language = engine.language(channelId)
        val state = when {
            target != null -> "Traduciendo este chat: envías en ${Languages.spanishName(target)}"
            mode == ChannelMode.OFF -> "Traducción desactivada en este chat"
            language != null -> "Conversación en ${Languages.spanishName(language)}: no se traduce"
            else -> "Idioma aún sin detectar: no se traduce"
        }
        val action = when {
            mode != ChannelMode.AUTO -> "volver a automático"
            target != null -> "desactivar aquí"
            else -> "activar aquí"
        }
        return "$state. Toca para $action"
    }

    // ---------- Sending ----------

    /**
     * Sends and edits from the chat box. One that has to be translated is held (Discord doesn't send it and the
     * chat box keeps its text) and replayed once translated, so the chat box is only cleared if it goes out.
     */
    private fun patchOutgoing() {
        val send = ChatInputViewModel::class.java.declaredMethods.first { it.name == "sendMessage" && it.parameterTypes.size == 6 }
        patcher.patch(send, PreHook { call -> onSend(send, call) })
    }

    private fun onSend(method: Method, call: XC_MethodHook.MethodHookParam) {
        val content = call.args[2] as? MessageContent ?: return
        // Our own replay.
        if (resending.remove(content)) return
        val engine = engine ?: return
        val viewModel = call.thisObject as ChatInputViewModel
        val state = viewModel.viewState as? ChatInputViewModel.ViewState.Loaded ?: return
        val text = content.textContent ?: return
        val editing = state.editingMessage?.message?.takeIf { state.isEditing }
        val channelId = state.channelId
        val args = call.args.copyOf()
        val held = Held(
            replace = { translated ->
                ReflectUtils.setField(content, "textContent", translated)
                // Discord sends it again itself after compressing images.
                if (editing == null) engine.markTranslated(translated)
            },
            resume = { resend(method, viewModel, args, content, channelId, editing?.id) },
            refuse = {
                @Suppress("UNCHECKED_CAST")
                (args[5] as Function1<Boolean, Unit>).invoke(false)
            },
        )
        val hold = if (editing != null) engine.interceptEdit(chatMessage(editing), text, held) else engine.interceptSend(channelId, text, held)
        if (hold) call.result = null
    }

    private fun resend(method: Method, viewModel: ChatInputViewModel, args: Array<Any?>, content: MessageContent, channelId: Long, editingId: Long?) {
        // Discord sends to the chat shown at the time, so it must still be the same one.
        val state = viewModel.viewState as? ChatInputViewModel.ViewState.Loaded
        val nowEditing = state?.editingMessage?.message?.id?.takeIf { state.isEditing }
        if (state == null || state.channelId != channelId || nowEditing != editingId) {
            val outcome = if (editingId != null) "la edición no se ha guardado" else "el mensaje no se ha enviado"
            Utils.showToast("Has cambiado de chat mientras se traducía: $outcome", true)
            return
        }
        resending.add(content)
        try {
            method.invoke(viewModel, *args)
        } finally {
            resending.remove(content)
        }
    }

    /** The comment added when forwarding with the Fixes plugin, which sends it on its own. */
    private fun patchForward() {
        try {
            val fixes = PluginManager.plugins["Fixes"] ?: return
            val type = fixes.javaClass.classLoader?.loadClass("com.github.yutaplug.fixes.forward.ForwardFix") ?: return
            val send = type.declaredMethods.firstOrNull { it.name == "send" && it.parameterTypes.size == 3 } ?: return
            patcher.patch(
                send,
                PreHook { call ->
                    val note = call.args[2] as? String ?: return@PreHook
                    val channelId = call.args[1] as? Long ?: return@PreHook
                    // It is sent from a background thread; waiting on the main one would block it.
                    if (note.isEmpty() || Looper.myLooper() == Looper.getMainLooper()) return@PreHook
                    call.args[2] = translateForward(channelId, note)
                },
            )
        } catch (e: Throwable) {
            logger.error("No se ha podido preparar la traducción de los reenvíos", e)
        }
    }

    private fun translateForward(channelId: Long, note: String): String {
        val done = CountDownLatch(1)
        var result = note
        Utils.mainThread.post {
            val engine = engine
            if (engine == null) {
                done.countDown()
                return@post
            }
            try {
                engine.translateOutgoing(channelId, note, OutgoingKind.FORWARD) { outcome ->
                    if (outcome is Outgoing.Replaced) result = outcome.text
                    done.countDown()
                }
            } catch (e: Throwable) {
                logger.error("No se ha podido traducir el comentario del reenvío", e)
                done.countDown()
            }
        }
        done.await(30, TimeUnit.SECONDS)
        return result
    }

    // Discord swaps every command choice name found in a free-text option for the choice's value,
    // so "I like German bread" was sent as "I like de bread". Choices never belong in free text.
    private fun patchAutocomplete() {
        patcher.patch(
            AutocompleteExtensionsKt::class.java.getDeclaredMethod("replaceAutocompleteDataWithServerValues", String::class.java, Map::class.java),
            PreHook { call ->
                val mentions = call.args[1] as Map<*, *>
                if (mentions.values.any { it is ApplicationCommandChoiceAutocompletable }) {
                    call.args[1] = mentions.filterValues { it !is ApplicationCommandChoiceAutocompletable }
                }
            },
        )
    }

    private fun registerCommand() {
        val options = listOf(
            Utils.createCommandOption(
                ApplicationCommandType.STRING,
                "idioma",
                "Idioma al que traducirlo",
                required = true,
                choices = Languages.all.map { (code, _) -> Utils.createCommandChoice(Languages.label(code), code) },
            ),
            Utils.createCommandOption(ApplicationCommandType.STRING, "mensaje", "Lo que quieres enviar", required = true),
        )
        commands.registerCommand("translate", "Traduce un mensaje y lo envía", options) { ctx ->
            val target = ctx.getRequiredString("idioma")
            val content = ctx.getRequiredString("mensaje")
            try {
                val result = Translator.translate(content, target, service)
                // Already translated: it goes out as it is, before Discord sends it (posted after this).
                Utils.mainThread.post { engine?.markTranslated(result.text) }
                CommandsAPI.CommandResult(result.text, null, true)
            } catch (e: Throwable) {
                logger.error("No se ha podido traducir el mensaje de /translate", e)
                val reason = (e as? TranslationException)?.message
                CommandsAPI.CommandResult(if (reason != null) "No se ha podido traducir: $reason" else "No se ha podido traducir", null, false)
            }
        }
    }

    companion object {
        private const val OLD_PLUGIN = "TranslateMessages"
        private const val KEY_MIGRATED = "migratedFromTranslateMessages"
        private const val KEY_MY_LANGUAGE = "myLanguage"
        private const val KEY_FALLBACK = "fallbackLanguage"
        private const val KEY_MODES = "channelModes"
        private const val OLD_KEY_TARGET = "targetLanguage"
        private const val OLD_KEY_OUTGOING = "outgoingLanguage"
        private const val KEY_SERVICE = "service"
        private const val KEY_DEEPL_KEY = "deeplKey"
        private const val KEY_API_URL = "apiUrl"
        private const val KEY_API_KEY = "apiKey"

        const val SERVICE_GOOGLE = "google"
        const val SERVICE_DEEPL = "deepl"
        const val SERVICE_LIBRE = "libre"

        // The messages that decide a chat's language are among its last 60.
        private const val SAMPLE_WINDOW = 60

        // The desktop button's green.
        private const val ACTIVE_COLOR = 0xFF23A55A.toInt()
    }
}
