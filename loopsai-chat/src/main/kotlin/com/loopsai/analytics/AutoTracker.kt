package com.loopsai.analytics

import android.app.Activity
import android.app.Application
import android.graphics.Rect
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.widget.TextView
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import androidx.fragment.app.FragmentManager
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * Native DOM collector counterpart — port of web `collectors/page.ts` + the
 * touch/click resolver's "best-effort fallback" (iOS `AutoTracker` parallel).
 *
 * 1. `ActivityLifecycleCallbacks.onActivityResumed` → if neither the app nor
 *    `DataLayerCollector` emitted a richer `screen` within 150 ms, an
 *    automatic `screen_view` (+ `page_type` rule match, builtin classifier
 *    fallback) is produced.
 * 2. `Window.Callback.dispatchTouchEvent` `ACTION_UP` → the hit-test
 *    hierarchy is walked for TR/EN commerce button patterns + remote
 *    `event_triggers`; if the same action doesn't arrive via the
 *    data-layer/widget channel within 300 ms, a fallback event is emitted
 *    (`markDomFire` prevents double counting).
 * 3. Order confirmation — `confirm_*` rules + remembered cart emit
 *    `purchase_completed` with `items_inferred`/`dom_observed` (`markDomPurchase`
 *    30-min TTL).
 * 4. `activity.intent?.data` — deep-link UTM attribution.
 */
object AutoTracker {

    var autoTrackScreens = true
    var autoTrackTouches = false
        set(value) {
            val wasOff = !field
            field = value
            if (wasOff && value && installed) {
                main.post {
                    synchronized(trackedActivities) { trackedActivities.toList() }
                        .forEach { act ->
                            if (!act.isFinishing && !act.isDestroyed) {
                                wrapWindowCallback(act)
                            }
                        }
                }
            }
        }

    private val main by lazy { Handler(Looper.getMainLooper()) }
    @Volatile
    private var installed = false

    @Volatile
    private var lastAutoScreenAt = 0L

    @Volatile
    internal var activeStartedActivities = 0
        private set

    private val scrollLock = Any()
    private var maxScrollDepthPct: Int? = null

    internal fun takeMaxScrollDepthPct(): Int? = synchronized(scrollLock) {
        val v = maxScrollDepthPct
        maxScrollDepthPct = null
        v
    }

    internal fun recordScrollDepthPct(pct: Int) {
        if (pct <= 0) return
        val clamped = minOf(100, pct)
        synchronized(scrollLock) {
            maxScrollDepthPct = maxOf(maxScrollDepthPct ?: 0, clamped)
        }
    }

    /** Bumped on every install/uninstall — pending settle/touch callbacks
     * posted before a revoke stale out instead of firing post-revoke. */
    @Volatile
    private var generation = 0
    private val trackedActivities =
        java.util.Collections.synchronizedSet(
            java.util.Collections.newSetFromMap(java.util.WeakHashMap<Activity, Boolean>())
        )

    @Synchronized
    fun install(app: Application) {
        if (installed) return
        installed = true
        generation++
        main.post {
            app.registerActivityLifecycleCallbacks(Callbacks)
            synchronized(trackedActivities) { trackedActivities.toList() }.forEach { act ->
                if (!act.isFinishing && !act.isDestroyed) {
                    wrapWindowCallback(act)
                    (act as? FragmentActivity)?.supportFragmentManager
                        ?.registerFragmentLifecycleCallbacks(FragmentCallbacks, true)
                }
            }
        }
    }

    @Synchronized
    fun uninstall(app: Application) {
        if (!installed) return
        installed = false
        generation++
        main.post {
            app.unregisterActivityLifecycleCallbacks(Callbacks)
            synchronized(trackedActivities) { trackedActivities.toList() }.forEach { act ->
                val win = act.window
                val cb = win?.callback
                if (cb is AnalyticsWindowCallback) win.callback = cb.delegate
                (act as? FragmentActivity)?.supportFragmentManager
                    ?.unregisterFragmentLifecycleCallbacks(FragmentCallbacks)
            }
        }
    }

    private object Callbacks : Application.ActivityLifecycleCallbacks {
        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
            trackedActivities.add(activity)
            if (!installed) return
            activity.intent?.data?.let { SessionAttribution.captureDeepLink(it) }
            wrapWindowCallback(activity)
            (activity as? FragmentActivity)?.supportFragmentManager
                ?.registerFragmentLifecycleCallbacks(FragmentCallbacks, true)
        }

        override fun onActivityResumed(activity: Activity) {
            trackedActivities.add(activity)
            if (!installed) return
            wrapWindowCallback(activity)
            if (autoTrackScreens) activityResumed(activity)
        }

        override fun onActivityStarted(activity: Activity) {
            activeStartedActivities++
        }
        override fun onActivityPaused(activity: Activity) {}
        override fun onActivityStopped(activity: Activity) {
            if (activeStartedActivities > 0) activeStartedActivities--
        }
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
        override fun onActivityDestroyed(activity: Activity) {
            trackedActivities.remove(activity)
        }
    }

    private object FragmentCallbacks : FragmentManager.FragmentLifecycleCallbacks() {
        override fun onFragmentResumed(fm: FragmentManager, fragment: Fragment) {
            if (installed && autoTrackScreens) fragmentResumed(fragment)
        }
    }

    // MARK: - 1) Screen tracking (150 ms settle)

    private fun activityResumed(activity: Activity) {
        val info = screenInfo(activity) ?: return
        val root = activity.window?.decorView?.rootView
        val dom = domSnapshot(root)
        LoopsAIAnalytics.coreSnapshot?.emitter?.noteNavigation(info.path)
        settle(
            appearedAt = System.currentTimeMillis(),
            name = info.name,
            path = info.path,
            classNames = dom.classNames + info.className,
            identifiers = dom.identifiers + listOfNotNull(info.identifier),
            headingTexts = headingTexts(root),
            deepLinkUri = activity.intent?.data,
            dom = dom,
        )
    }

    private fun fragmentResumed(fragment: Fragment) {
        val cls = fragment.javaClass.name
        val skip = listOf(
            "androidx.", "com.google.", "LoopsAIChat", "NavHostFragment",
            "DialogFragment", "BottomSheet",
        )
        if (skip.any { cls.contains(it) }) return
        val root = fragment.view ?: return
        val tag = fragment.tag?.takeIf { it.isNotBlank() }
        // A fragment tag can carry user/route data (e.g. "user:buyer@x.com") —
        // sanitize before it becomes an identifier or path slug.
        val safeTag = tag?.let { Sanitizer.safeCode(it, 80) }
        val name = safeTag ?: cls.substringAfterLast('.')
        val path = "/" + slug(name)
        val dom = domSnapshot(root)
        LoopsAIAnalytics.coreSnapshot?.emitter?.noteNavigation(path)
        settle(
            appearedAt = System.currentTimeMillis(),
            name = name,
            path = path,
            classNames = dom.classNames + cls,
            identifiers = dom.identifiers + listOfNotNull(safeTag),
            headingTexts = headingTexts(root),
            deepLinkUri = fragment.activity?.intent?.data,
            dom = dom,
        )
    }

    /** Bounded native hierarchy snapshot — `dom_*` page rules and field
     * extractors resolve against visible class names, resource-id entry
     * names and their texts (the native DOM analog). */
    internal class DomSnapshot(
        val classNames: List<String>,
        val identifiers: List<String>,
        val idText: Map<String, String>,
        val classText: Map<String, String>,
    )

    private fun domSnapshot(root: View?): DomSnapshot {
        val classNames = mutableListOf<String>()
        val identifiers = mutableListOf<String>()
        val idText = mutableMapOf<String, String>()
        val classText = mutableMapOf<String, String>()
        if (root == null) return DomSnapshot(classNames, identifiers, idText, classText)
        fun walk(view: View, depth: Int) {
            if (depth >= 7 || identifiers.size >= 40 || view.visibility != View.VISIBLE) return
            val cls = view.javaClass.name
            classNames.add(cls)
            val text = when (view) {
                is TextView -> view.text?.toString()
                else -> view.contentDescription?.toString()
            }?.takeIf { it.isNotBlank() }?.take(200)
            val entryName = runCatching {
                if (view.id != View.NO_ID) view.resources.getResourceEntryName(view.id) else null
            }.getOrNull()
            if (!entryName.isNullOrEmpty()) {
                identifiers.add(entryName)
                if (text != null && !idText.containsKey(entryName)) idText[entryName] = text
            }
            if (text != null && !classText.containsKey(cls)) classText[cls] = text
            if (view is ViewGroup) for (i in 0 until view.childCount) walk(view.getChildAt(i), depth + 1)
        }
        walk(root, 0)
        return DomSnapshot(classNames, identifiers, idText, classText)
    }

    /** Shared 150 ms settle: the `screen_view` emit first (if no richer
     * screen already fired inside the window) so a confirmation screen's
     * `purchase_completed` is always ordered after its own page view, then
     * the order-confirmation gate. */
    private fun settle(
        appearedAt: Long,
        name: String,
        path: String,
        classNames: List<String>,
        identifiers: List<String>,
        headingTexts: List<String>,
        deepLinkUri: android.net.Uri?,
        dom: DomSnapshot,
    ) {
        val gen = generation
        main.postDelayed({
            if (gen != generation || !autoTrackScreens) return@postDelayed
            val core = LoopsAIAnalytics.coreSnapshot
            if (core == null) {
                LoopsAIAnalytics.screen(name, path)
                return@postDelayed
            }
            if (!core.started) {
                if (!core.consent.isRevoked && core.emitter.pendingRemoteDecision) {
                    core.emitter.autoScreen(name, path, builtinPageType(path, name))
                }
                return@postDelayed
            }
            if (core.consent.isRevoked) return@postDelayed
            val rules = core.remoteRules
            val engine = rules?.let { RulesEngine(it) }
            val isConfirm = engine != null && engine.isOrderConfirmation(path, headingTexts)
            // Extract the order number before the dedup decision — a second
            // order on the same confirmation path must not be suppressed.
            val orderFields = if (isConfirm) engine.extractOrderFields(headingTexts) else null

            // Settle: an app/data-layer screen within the window wins. Runs
            // before the fallback purchase below to keep screen_view ordered
            // ahead of purchase_completed for the same screen.
            if (core.emitter.lastScreenEmittedAt <= appearedAt) {
                val pageType = engine?.matchPageType(
                    path = path,
                    deepLinkUri = deepLinkUri,
                    classNames = classNames,
                    identifiers = identifiers,
                ) ?: builtinPageType(path, name)
                lastAutoScreenAt = System.currentTimeMillis()
                core.emitter.autoScreen(name, path, pageType)
            }

            // Order-confirmation fallback — serialized on the emitter queue
            // AFTER `autoScreen`'s emitScreen (visit-flag reset + screen_view
            // ordering), so the dedup decision can't race the transition and
            // a host purchase that landed in between still wins.
            if (isConfirm && engine != null) {
                core.emitter.performOrdered {
                    if (!autoTrackScreens || core.consent.isRevoked) return@performOrdered
                    if (Dedup.wasPurchaseEmittedThisVisit() ||
                        core.store.wasRecentDomPurchase(path, orderFields?.first)) {
                        return@performOrdered
                    }
                    core.store.markDomPurchase(path, orderFields?.first)
                    Dedup.markDomPurchaseEmitted()
                    val props = mutableMapOf<String, Any?>(
                        "client_observed" to true,
                        "dom_observed" to true,
                    )
                    orderFields?.first?.let { props["transaction_id"] = it }
                    orderFields?.second?.let { props["value"] = it }
                    val domEvent = JSONObject().apply {
                        put("__dom_ids", JSONObject(dom.idText))
                        put("__dom_classes", JSONObject(dom.classText))
                    }
                    val extracted = engine.extractFields(path, deepLinkUri, domEvent)
                    if (props["transaction_id"] == null) {
                        (extracted["transaction_id"] ?: extracted["purchase.transaction_id"])
                            ?.let { Sanitizer.normalizeTransactionId(it) }
                            ?.let { props["transaction_id"] = it }
                    }
                    if (props["value"] == null) {
                        (extracted["value"] ?: extracted["purchase.value"])
                            ?.let { Sanitizer.parseNumber(it) }
                            ?.let { props["value"] = it }
                    }
                    val remembered = core.store.rememberedCartItems()
                    if (remembered.isNotEmpty()) {
                        props["items"] = JSONArray().apply {
                            remembered.forEach { put(JSONObject(it)) }
                        }
                        props["items_inferred"] = true
                    }
                    core.emitter.track("purchase_completed", path, props, sanitize = false)
                }
            }
        }, 150)
    }

    private class ScreenInfo(
        val name: String,
        val path: String,
        val className: String,
        val identifier: String?,
    )

    private fun screenInfo(activity: Activity): ScreenInfo? {
        val cls = activity.javaClass.name
        val skip = listOf(
            "LoopsAIChatActivity", "WebViewActivity", "BrowserActivity",
            "com.android.", "androidx.navigation.", "SBlurbActivity",
        )
        if (skip.any { cls.contains(it) }) return null
        if (activity.isFinishing || activity.isDestroyed) return null

        val simple = cls.substringAfterLast('.')
        // An activity without its own title inherits the app label (often
        // identical across every activity) — that is not a useful route, so
        // fall back to the class name instead of merging every such screen.
        val appLabel = runCatching {
            activity.applicationInfo.loadLabel(activity.packageManager).toString()
        }.getOrNull()
        val rawTitle = activity.title?.toString()?.takeIf { it.isNotBlank() && it != appLabel }
        val name = rawTitle ?: simple
        // Slugging destroys the `@`/digit-run shape sanitizePath looks for —
        // "buyer@example.com" would otherwise become the unredacted path
        // segment "buyer-example-com". Reject PII-shaped titles up front.
        val path = if (Sanitizer.safeCode(name, 200) != null) "/" + slug(name) else "/screen"
        return ScreenInfo(name, path, cls, rawTitle)
    }

    /** Builtin `page_type` classifier — remote `page_rules` override wins;
     * this is the fallback heuristic (`home`, `listing`, `detail`, `cart`,
     * `checkout`, `search`). */
    private fun builtinPageType(path: String, name: String): String? {
        val p = "$path $name".lowercase()
        return when {
            Regex("""(checkout|odeme|ödeme|payment|teslimat|adres)""").containsMatchIn(p) -> "checkout"
            Regex("""(cart|basket|sepet)""").containsMatchIn(p) -> "cart"
            Regex("""(search|arama|sonuc)""").containsMatchIn(p) -> "search"
            Regex("""(detail|product|urun|ürün|/p[-/]|item)""").containsMatchIn(p) -> "detail"
            Regex("""(list|category|kategori|collection|koleksiyon|catalog)""").containsMatchIn(p) -> "listing"
            Regex("""(home|main|ana|anasayfa|dashboard)""").containsMatchIn(p) -> "home"
            else -> null
        }
    }

    private fun headingTexts(root: View?): List<String> {
        val out = mutableListOf<String>()
        fun walk(view: View, depth: Int) {
            if (out.size >= 12 || depth >= 6) return
            if (view is TextView) {
                val text = view.text?.toString()
                val heading = android.os.Build.VERSION.SDK_INT >= 28 &&
                    view.isAccessibilityHeading
                val headingPx = TypedValue.applyDimension(
                    TypedValue.COMPLEX_UNIT_SP, 17f, view.resources.displayMetrics)
                if (!text.isNullOrEmpty() && (view.textSize >= headingPx || heading)) {
                    out.add(text)
                }
            } else if (view.contentDescription != null &&
                android.os.Build.VERSION.SDK_INT >= 28 && view.isAccessibilityHeading) {
                out.add(view.contentDescription.toString())
            }
            if (view is ViewGroup) {
                for (i in 0 until view.childCount) walk(view.getChildAt(i), depth + 1)
            }
        }
        root?.let { walk(it, 0) }
        return out
    }

    // MARK: - 2) Touch resolver (Window.Callback wrap)

    private val BUILTIN_BUTTON_PATTERNS = listOf(
        Regex("""sepete|add ?to ?(cart|basket|bag)|hemen al|buy now""", RegexOption.IGNORE_CASE) to "add_to_cart",
        Regex("""sepetten|remove ?from ?(cart|basket|bag)|sil|kald[ıi]r""", RegexOption.IGNORE_CASE) to "remove_from_cart",
        Regex("""ödemeye geç|odeme|checkout|siparişi? tamamla|complete (the )?order""", RegexOption.IGNORE_CASE) to "begin_checkout",
        Regex("""favoriden (çıkar|cikar)|remove ?(from)? ?wish ?list""", RegexOption.IGNORE_CASE) to "remove_from_wishlist",
        Regex("""favori|wish ?list|beğen""", RegexOption.IGNORE_CASE) to "add_to_wishlist",
    )

    private fun wrapWindowCallback(activity: Activity) {
        if (!autoTrackTouches) return
        val window = activity.window ?: return
        val current = window.callback ?: return
        if (current is AnalyticsWindowCallback) return
        window.callback = AnalyticsWindowCallback(current, activity)
    }

    private class AnalyticsWindowCallback(
        internal val delegate: Window.Callback,
        private val activity: Activity,
    ) : Window.Callback {

        private var downX = 0f
        private var downY = 0f
        private var downHit: java.lang.ref.WeakReference<View>? = null
        private var gestureMoved = false

        override fun dispatchTouchEvent(event: MotionEvent): Boolean {
            if (installed && autoTrackTouches) {
                try {
                    when (event.actionMasked) {
                        MotionEvent.ACTION_DOWN -> {
                            downX = event.rawX
                            downY = event.rawY
                            gestureMoved = false
                            downHit = activity.window?.decorView?.let {
                                findViewAt(it, event.rawX.toInt(), event.rawY.toInt())
                            }?.let { java.lang.ref.WeakReference(it) }
                        }
                        MotionEvent.ACTION_MOVE -> {
                            val slop = android.view.ViewConfiguration.get(activity).scaledTouchSlop
                            val dx = event.rawX - downX
                            val dy = event.rawY - downY
                            if (dx * dx + dy * dy > slop * slop) gestureMoved = true
                        }
                        MotionEvent.ACTION_CANCEL -> {
                            gestureMoved = true
                            downHit = null
                        }
                        MotionEvent.ACTION_UP -> {
                            activity.window?.decorView?.let { sampleScrollDepth(it) }
                            val slop = android.view.ViewConfiguration.get(activity).scaledTouchSlop
                            val dx = event.rawX - downX
                            val dy = event.rawY - downY
                            val withinSlop = !gestureMoved && (dx * dx + dy * dy <= slop * slop)
                            if (withinSlop) {
                                resolveTouch(event.rawX.toInt(), event.rawY.toInt(), downHit?.get())
                            }
                            downHit = null
                        }
                    }
                } catch (_: Exception) { }
            }
            return delegate.dispatchTouchEvent(event)
        }

        private fun sampleScrollDepth(root: View) {
            var bestArea = 0
            var bestPct: Int? = null
            fun walk(view: View, depth: Int) {
                if (depth >= 10 || view.visibility != View.VISIBLE) return
                val scrollable = view.canScrollVertically(1) || view.canScrollVertically(-1)
                val h = view.height
                val w = view.width
                if (scrollable && h > 80) {
                    val metrics = verticalScrollMetrics(view)
                    val totalRange = metrics?.first ?: if (view is ViewGroup && view.childCount > 0) {
                        (0 until view.childCount).sumOf { view.getChildAt(it).height }
                    } else 0
                    val visibleBottom = metrics?.second ?: maxOf(0, view.scrollY + h)
                    if (totalRange > h + 1) {
                        val area = w * h
                        if (area > bestArea) {
                            bestArea = area
                            val pct = ((visibleBottom.toDouble() / totalRange.toDouble()) * 100.0).toInt()
                            bestPct = pct.coerceIn(1, 100)
                        }
                    }
                }
                if (view is ViewGroup) {
                    for (i in 0 until view.childCount) walk(view.getChildAt(i), depth + 1)
                }
            }
            walk(root, 0)
            bestPct?.let { recordScrollDepthPct(it) }
        }

        private fun verticalScrollMetrics(view: View): Pair<Int, Int>? {
            if (view is androidx.core.view.ScrollingView) {
                val range = view.computeVerticalScrollRange()
                val extent = view.computeVerticalScrollExtent()
                val offset = view.computeVerticalScrollOffset()
                if (range > 0 && extent > 0) return range to (offset + extent)
            }
            return runCatching {
                val cls = View::class.java
                val r = (cls.getDeclaredMethod("computeVerticalScrollRange").apply { isAccessible = true }.invoke(view) as? Int) ?: 0
                val e = (cls.getDeclaredMethod("computeVerticalScrollExtent").apply { isAccessible = true }.invoke(view) as? Int) ?: 0
                val o = (cls.getDeclaredMethod("computeVerticalScrollOffset").apply { isAccessible = true }.invoke(view) as? Int) ?: 0
                if (r > 0 && e > 0) r to (o + e) else null
            }.getOrNull()
        }

        private fun resolveTouch(x: Int, y: Int, downTarget: View?) {
            val root = activity.window?.decorView ?: return
            val hit = findViewAt(root, x, y) ?: return
            if (downTarget != null && !sameControlBranch(downTarget, hit)) return
            if (hit is TextView) {
                tappedUrlInTextView(hit, x, y)?.let { LoopsAIAnalytics.trackLinkClick(it) }
            }
            var buttonText: String? = null
            var identifier: String? = null
            var cellName: String? = null
            var cellPrice: Double? = null
            val classNames = mutableListOf<String>()
            val attrCandidates = mutableListOf<View>()
            var node: View? = hit
            var hops = 0
            while (node != null && hops < 8) {
                attrCandidates.add(node)
                if (identifier == null) identifier = resourceName(node)
                if (buttonText == null) {
                    buttonText = when (node) {
                        is TextView -> node.text?.toString()?.takeIf { it.isNotBlank() }
                            ?: node.contentDescription?.toString()
                        else -> node.contentDescription?.toString()
                    }
                }
                classNames.add(node.javaClass.name)
                if (cellName == null) {
                    extractCellInfo(node, excludeText = buttonText)?.let { (n, p) -> cellName = n; cellPrice = p }
                }
                node = node.parent as? View
                hops++
            }
            val attrResolver: (String) -> String? = { attr ->
                attrCandidates.firstNotNullOfOrNull { v -> readViewAttr(v, attr) }
            }
            val event = matchTouch(buttonText, identifier, classNames, attrResolver) ?: return
            // Captured now, not inside the delayed block — a navigation
            // within the 300 ms fallback window must not relabel this tap
            // with the next screen's path/product context.
            val capturedPath = LoopsAIAnalytics.coreSnapshot?.emitter?.routeAttributionPath ?: "/"
            val capturedDetailCtx = LoopsAIAnalytics.coreSnapshot?.emitter?.currentScreenContext

            val gen = generation
            Handler(Looper.getMainLooper()).postDelayed({
                if (gen != generation || !autoTrackTouches) return@postDelayed
                val core = LoopsAIAnalytics.coreSnapshot ?: return@postDelayed
                if (!core.started || core.consent.isRevoked) return@postDelayed
                var productId = ""
                var productName: String? = null
                var price: Double? = cellPrice

                if (cellName != null) {
                    ProductCatalog.findByName(cellName!!)?.let {
                        productId = it.productId
                        productName = it.name
                        price = price ?: it.price
                    }
                        ?: ProductCatalog.findByTitleFragment(cellName!!)?.let {
                            productId = it.productId
                            productName = it.name
                            price = price ?: it.price
                        }
                }
                if (productId.isEmpty()) {
                    val detail = (capturedDetailCtx as? AnalyticsScreenContext.Detail)?.item
                    val safePid = detail?.safeProductId
                    if (detail != null && safePid != null) {
                        productId = safePid
                        productName = detail.name ?: productName
                        price = price ?: detail.price
                    }
                }
                if (productId.isNotEmpty()) {
                    ProductCatalog.lookup(productId)?.let {
                        productName = it.name ?: productName
                        price = price ?: it.price
                    }
                }

                if (event == "begin_checkout" && Dedup.wasCheckoutEmittedThisVisit()) return@postDelayed
                if (Dedup.consumeWidgetAction(event)) return@postDelayed
                if (Dedup.wasRecentlyFiredViaDom(event, productId)) return@postDelayed
                val props = mutableMapOf<String, Any?>()
                if (productId.isNotEmpty()) props["product_id"] = productId
                productName?.let { Sanitizer.boundedString(it, 200)?.let { n -> props["item_name"] = n } }
                price?.let { props["price"] = it }
                core.emitter.track(event, capturedPath, props)
                // A host/Firebase reflection of this same action arriving
                // inside the window is a late echo of the tap, not a new
                // user action — mark so the data-layer ingest consumes it.
                Dedup.markNativeFallback(event, productId)
                if (event == "begin_checkout") Dedup.markCheckoutEmitted()

                if (event == "add_to_cart" && productId.isNotEmpty()) {
                    core.store.rememberCartItems(listOf(mapOf("product_id" to productId)))
                } else if (event == "remove_from_cart" && productId.isNotEmpty()) {
                    core.store.forgetCartItem(productId)
                }
            }, 300)
        }

        private fun matchTouch(
            buttonText: String?,
            identifier: String?,
            classNames: List<String>,
            dataAttrValue: ((String) -> String?)? = null,
        ): String? {
            LoopsAIAnalytics.coreSnapshot?.remoteRules?.let { rules ->
                val engine = RulesEngine(rules)
                for (className in classNames) {
                    engine.matchTouchEvent(buttonText, identifier, className, dataAttrValue)?.let { return it }
                }
            }
            val text = buttonText ?: return null
            for ((pattern, event) in BUILTIN_BUTTON_PATTERNS) {
                if (pattern.containsMatchIn(text)) return event
            }
            return null
        }

        private fun sameControlBranch(a: View, b: View): Boolean {
            if (a === b) return true
            var cur: View? = a
            var hops = 0
            while (cur != null && hops < 8) {
                if (cur === b) return true
                cur = cur.parent as? View
                hops++
            }
            cur = b
            hops = 0
            while (cur != null && hops < 8) {
                if (cur === a) return true
                cur = cur.parent as? View
                hops++
            }
            return false
        }

        private fun tappedUrlInTextView(tv: TextView, rawX: Int, rawY: Int): String? {
            val spanned = tv.text as? android.text.Spanned ?: return null
            val layout = tv.layout ?: return null
            if (tv.movementMethod !is android.text.method.LinkMovementMethod && !tv.linksClickable) return null
            val loc = IntArray(2)
            tv.getLocationOnScreen(loc)
            val lx = rawX - loc[0] - tv.totalPaddingLeft + tv.scrollX
            val ly = rawY - loc[1] - tv.totalPaddingTop + tv.scrollY
            if (lx < 0 || ly < 0) return null
            val line = layout.getLineForVertical(ly)
            if (lx < layout.getLineLeft(line) || lx > layout.getLineRight(line)) return null
            val offset = layout.getOffsetForHorizontal(line, lx.toFloat())
            val spans = spanned.getSpans(offset, offset, android.text.style.URLSpan::class.java)
            return (
                spans.firstOrNull { offset in spanned.getSpanStart(it) until spanned.getSpanEnd(it) }
                    ?: spans.firstOrNull { offset == spanned.getSpanEnd(it) && spanned.getSpanStart(it) < spanned.getSpanEnd(it) }
                )?.url
        }

        private fun readViewAttr(view: View, attr: String): String? {
            val keys = listOf(attr, attr.removePrefix("data-"))
            when (val tag = view.tag) {
                is Map<*, *> -> for (k in keys) (tag[k] as? String)?.let { return it }
                is JSONObject -> for (k in keys) tag.optString(k).takeIf { it.isNotEmpty() }?.let { return it }
                is Bundle -> for (k in keys) tag.getString(k)?.let { return it }
                is String -> for (k in keys) {
                    if (tag.startsWith("$k=")) return tag.substring(k.length + 1)
                }
            }
            return null
        }

        override fun dispatchKeyEvent(event: KeyEvent) = delegate.dispatchKeyEvent(event)
        override fun dispatchKeyShortcutEvent(event: KeyEvent) = delegate.dispatchKeyShortcutEvent(event)
        override fun dispatchTrackballEvent(event: MotionEvent) = delegate.dispatchTrackballEvent(event)
        override fun dispatchGenericMotionEvent(event: MotionEvent) = delegate.dispatchGenericMotionEvent(event)
        override fun dispatchPopulateAccessibilityEvent(event: AccessibilityEvent) =
            delegate.dispatchPopulateAccessibilityEvent(event)
        override fun onCreatePanelView(featureId: Int) = delegate.onCreatePanelView(featureId)
        override fun onCreatePanelMenu(featureId: Int, menu: android.view.Menu) =
            delegate.onCreatePanelMenu(featureId, menu)
        override fun onPreparePanel(featureId: Int, view: View?, menu: android.view.Menu) =
            delegate.onPreparePanel(featureId, view, menu)
        override fun onMenuOpened(featureId: Int, menu: android.view.Menu) =
            delegate.onMenuOpened(featureId, menu)
        override fun onMenuItemSelected(featureId: Int, item: android.view.MenuItem) =
            delegate.onMenuItemSelected(featureId, item)
        override fun onWindowAttributesChanged(attrs: WindowManager.LayoutParams) =
            delegate.onWindowAttributesChanged(attrs)
        override fun onContentChanged() = delegate.onContentChanged()
        override fun onWindowFocusChanged(hasFocus: Boolean) = delegate.onWindowFocusChanged(hasFocus)
        override fun onAttachedToWindow() = delegate.onAttachedToWindow()
        override fun onDetachedFromWindow() = delegate.onDetachedFromWindow()
        override fun onPanelClosed(featureId: Int, menu: android.view.Menu) =
            delegate.onPanelClosed(featureId, menu)
        override fun onSearchRequested() = delegate.onSearchRequested()
        override fun onSearchRequested(searchEvent: android.view.SearchEvent) =
            delegate.onSearchRequested(searchEvent)
        override fun onWindowStartingActionMode(callback: android.view.ActionMode.Callback) =
            delegate.onWindowStartingActionMode(callback)
        override fun onWindowStartingActionMode(callback: android.view.ActionMode.Callback, type: Int) =
            delegate.onWindowStartingActionMode(callback, type)
        override fun onActionModeStarted(mode: android.view.ActionMode) =
            delegate.onActionModeStarted(mode)
        override fun onActionModeFinished(mode: android.view.ActionMode) =
            delegate.onActionModeFinished(mode)
    }

    // MARK: - Helpers

    private fun findViewAt(root: View, x: Int, y: Int): View? {
        val rect = Rect()
        val loc = IntArray(2)
        fun walk(view: View): View? {
            view.getLocationOnScreen(loc)
            view.getHitRect(rect)
            rect.offsetTo(loc[0], loc[1])
            if (!rect.contains(x, y)) return null
            if (view is ViewGroup) {
                for (i in view.childCount - 1 downTo 0) {
                    walk(view.getChildAt(i))?.let { return it }
                }
            }
            return view.takeIf { it.visibility == View.VISIBLE }
        }
        return walk(root)
    }

    private fun resourceName(view: View): String? {
        if (view.id == View.NO_ID) return null
        return try {
            view.resources.getResourceEntryName(view.id)
        } catch (_: Exception) {
            null
        }
    }

    /** Nearest card/cell ancestor's own label + price — the touched product's
     * identity is resolved from its own container, not `items.first`. */
    private fun extractCellInfo(node: View, excludeText: String? = null): Pair<String, Double?>? {
        if (node !is ViewGroup) return null
        var title: String? = null
        var price: Double? = null
        val texts = mutableListOf<String>()
        fun walk(view: View, depth: Int) {
            if (depth >= 5 || texts.size >= 8) return
            if (view is TextView) {
                view.text?.toString()?.takeIf { it.isNotBlank() }?.let { texts.add(it) }
            }
            if (view is ViewGroup) {
                for (i in 0 until view.childCount) walk(view.getChildAt(i), depth + 1)
            }
        }
        walk(node, 0)
        for (t in texts) {
            val p = Sanitizer.parseNumber(t)
            if (p != null && price == null && t.length <= 24 &&
                Regex("""\d""").containsMatchIn(t) &&
                (t.contains(Regex("""[TL€$£₺]""")) || t.contains(Regex("""[.,]""")))) {
                price = p
            } else if (title == null && t.length in 3..120 &&
                t != excludeText &&
                Sanitizer.parseNumber(t) == null &&
                BUILTIN_BUTTON_PATTERNS.none { (re, _) -> re.containsMatchIn(t) }) {
                title = t
            }
        }
        return title?.let { it to price }
    }

    private fun slug(name: String): String {
        val separated = name
            .replace(Regex("([a-z0-9])([A-Z])"), "$1-$2")
            .replace(Regex("([A-Z]+)([A-Z][a-z])"), "$1-$2")
        val folded = java.text.Normalizer.normalize(separated.lowercase(Locale.US), java.text.Normalizer.Form.NFD)
            .replace(Regex("\\p{M}+"), "")
        return folded.replace(Regex("[^a-z0-9]+"), "-").trim('-').take(80)
    }
}
