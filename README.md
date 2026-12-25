# Loops AI Chat SDK for Android

[![Kotlin](https://img.shields.io/badge/Kotlin-2.0+-blue.svg)](https://kotlinlang.org)
[![Platform](https://img.shields.io/badge/platform-Android%207.0%2B-green.svg)](https://developer.android.com)
[![License](https://img.shields.io/badge/license-Proprietary-red.svg)](LICENSE)

The official Android SDK for [Loops AI](https://loopsai.com) — embed AI-powered chat into any Android app with a few lines of code. Supports both **Views/Fragments** and **Jetpack Compose**.

---

## Installation

### Gradle (JitPack)

Add the JitPack repository to your project-level `settings.gradle.kts`:

```kotlin
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
        maven(url = "https://jitpack.io")
    }
}
```

Add the dependency to your app-level `build.gradle.kts`:

```kotlin
dependencies {
    implementation("com.github.loopsmartai:loopsai-sdk-android:1.6.0")
}
```

### Direct AAR

For private distributions, download the release AAR from GitHub Releases and add it to your `libs/` folder:

```kotlin
dependencies {
    implementation(files("libs/loopsai-chat-1.0.0.aar"))
}
```

---

## Quick Start

### Jetpack Compose

```kotlin
import com.loopsai.chat.LoopsAIChatConfig
import com.loopsai.chat.LoopsAIChatView

@Composable
fun MyScreen() {
    var isChatOpen by remember { mutableStateOf(false) }
    val config = LoopsAIChatConfig(agentId = "your_agent_id")

    Button(onClick = { isChatOpen = true }) {
        Text("Open Chat")
    }

    if (isChatOpen) {
        LoopsAIChatView(
            config = config,
            modifier = Modifier.fillMaxSize(),
            onClose = { isChatOpen = false }
        )
    }
}
```

### Activity (Simplest)

```kotlin
import com.loopsai.chat.LoopsAIChat
import com.loopsai.chat.LoopsAIChatConfig

class MainActivity : AppCompatActivity() {
    fun openChat() {
        val config = LoopsAIChatConfig(agentId = "your_agent_id")
        LoopsAIChat.openAsActivity(this, config)
    }
}
```

### Fragment

```kotlin
import com.loopsai.chat.LoopsAIChat
import com.loopsai.chat.LoopsAIChatConfig

class MainActivity : AppCompatActivity() {
    fun openChat() {
        val config = LoopsAIChatConfig(agentId = "your_agent_id")
        LoopsAIChat.open(
            fragmentManager = supportFragmentManager,
            containerId = R.id.container,
            config = config
        )
    }
}
```

---

## Configuration

`LoopsAIChatConfig` accepts the following parameters:

| Parameter | Type | Required | Default | Description |
|---|---|---|---|---|
| `agentId` | `String` | Yes | — | Your Loops AI agent identifier |
| `environment` | `LoopsEnvironment` | No | `Production` | `Production` (chat.loopsai.com) or `Custom(url)` (on-prem) |
| `initialContext` | `LoopsAIChatContext` | No | `null` | Product and user context |
| `features` | `LoopsFeatureFlags` | No | `DEFAULT` | Flow-mode overrides (VTO/search/…); absent flags defer to server config |
| `analytics` | `LoopsAnalyticsConfig` | No | `DEFAULT` | Always-on Loops sink + optional customer adapter |
| `locale` | `String` | No | `null` | Language code (e.g., `"en"`, `"tr"`) |
| `showCloseButton` | `Boolean` | No | `true` | Show native close button (top-right overlay) |
| `closeButtonSlotWidthDp` | `Int` | No | `36` | Width (dp) the chat header and panels keep free for the close button |
| `headerLayout` | `LoopsHeaderLayout?` | No | `null` | Header actions per side, e.g. `LoopsHeaderLayout(left = listOf(LoopsHeaderAction.HISTORY), right = listOf(LoopsHeaderAction.FAVORITES))`. `null` keeps the default |
| `startFresh` | `Boolean` | No | `false` | Start a new conversation on load instead of resuming the last one |
| `keepAliveEnabled` | `Boolean` | No | `true` | Keep the chat runtime warm for instant reopen (shared WebView pool) |
| `developmentMode` | `Boolean` | No | `false` | Load the chat even when the agent's web channel is inactive (staging/QA) |
| `designMode` | `Boolean` | No | `false` | Same override for design/preview builds |

> Mirrors the iOS SDK's public API. Both platforms speak
> the same typed bridge and emit canonical analytics events of the same shape,
> labelled with their own channel (`channel: "android"` here, `"ios"` on iOS).

---

## Context

Pass product and user context to personalize the chat experience:

```kotlin
val config = LoopsAIChatConfig(
    agentId = "your_agent_id",
    initialContext = LoopsAIChatContext(
        productContext = mapOf(
            "productCode" to "SKU-12345",
            "productName" to "Classic T-Shirt"
        ),
        userContext = mapOf(
            "userId" to "u_42",
            "firstName" to "John",
            "email" to "john@example.com"
        )
    )
)
```

### Updating Context at Runtime

```kotlin
val fragment = LoopsAIChat.newFragment(config)

fragment.updateContext(LoopsAIChatContext(
    productContext = mapOf("productCode" to "SKU-67890")
))
```

---

## Integration Patterns

### 1. Activity — Simplest Integration

Open chat as a standalone Activity. No Fragment management needed:

```kotlin
LoopsAIChat.openAsActivity(context, config)
```

### 2. Fragment — Flexible Integration

Embed the chat Fragment into any container:

```kotlin
// Via convenience API
LoopsAIChat.open(
    fragmentManager = supportFragmentManager,
    containerId = R.id.container,
    config = config,
    listener = myListener
)

// Or create Fragment manually
val fragment = LoopsAIChat.newFragment(config, listener = myListener)
supportFragmentManager.beginTransaction()
    .replace(R.id.container, fragment)
    .addToBackStack(null)
    .commit()
```

### 3. Jetpack Compose

Use the composable wrapper for Compose-based apps:

```kotlin
LoopsAIChatView(
    config = config,
    modifier = Modifier.fillMaxSize(),
    onClose = { /* handle close */ },
    onOpenUrl = { url -> /* handle URL */ }
)
```

---

## Convenience Methods

```kotlin
val fragment = LoopsAIChat.newFragment(config)

fragment.sendMessage("I need help with sizing")
fragment.suggestSize()
fragment.startVirtualTryOn(mapOf("productCode" to "SKU-12345"))
fragment.startTryOnFromQuote()
fragment.quoteProduct(mapOf("productCode" to "SKU-12345"))   // card above the input
fragment.clearProductQuote()
fragment.openWithSearch("blue dress")
fragment.syncCustomerDetails("cust_42")  // personalize after login
fragment.setWebsiteFont("Inter, sans-serif")
fragment.startNewConversation()          // discard resume pointer, start fresh
fragment.closeOverlays()                 // close overlays on a back gesture
```

---

## Availability (server-controlled on/off)

Turn chat on/off from the dashboard **without an app update** — the Android
channel has its own Active/Passive toggle in the Channels tab, independent of web
and iOS. While the Android channel is unset (never configured), availability
falls back to the web channel's `embedEnabled` gate. Query it before showing
your chat entry point:

```kotlin
LoopsAIChat.fetchAvailability("your_agent_id") { available ->
    chatButton.isVisible = available
}
```

Use this to keep chat off at release and flip it on later, or disable it for
maintenance. It fails **open** (returns `true`) on a network error, so a transient
blip never hides a working chat. For staging/QA builds that must load even while
the channel is inactive, set `developmentMode = true` (or `designMode = true`) on
the config.

---

## Data & session management

```kotlin
// Drop the warm WebView pool (logout / memory pressure). Cookies & storage kept.
LoopsAIChat.clearWebCache()

// Full wipe: warm runtimes + native session + web cookies / localStorage / cache.
// The next presentation cold-loads a brand-new pseudonymous identity.
LoopsAIChat.resetAllData(context)
```

---

## Listener

`LoopsAIChatListener` notifies your app of chat lifecycle and native actions
(mirrors the iOS `LoopsAIChatDelegate`):

| Method | Description |
|---|---|
| `onReady(fragment)` | Bridge is live and context applied |
| `onMessageEvent(fragment, event)` | A chat message / overlay frame crossed the bridge |
| `onResponding(fragment, isResponding)` | Bot started/stopped responding |
| `onAnalyticsEvent(fragment, event)` | Canonical analytics event (`channel: "android"`) |
| `onProductQuoteChanged(fragment, quote)` | Active product quote changed (`null` = cleared) |
| `onConversationActive(fragment)` | A conversation became active |
| `onError(fragment, error)` | Load / bridge / session error |
| `onCloseRequested(fragment)` | Chat requested to be closed |
| `onOpenUrlRequested(fragment, url)` | Chat requested to open an external URL |

All methods have default implementations. For Compose, use the matching `on…`
lambdas in `LoopsAIChatView`.

```kotlin
class MyActivity : AppCompatActivity(), LoopsAIChatListener {
    override fun onCloseRequested(fragment: LoopsAIChatFragment) {
        supportFragmentManager.popBackStack()
    }

    override fun onAnalyticsEvent(fragment: LoopsAIChatFragment, event: LoopsAnalyticsEvent) {
        // event.event, event.payload (canonical event shape)
    }
}

// Compose callbacks
LoopsAIChatView(
    config = config,
    onClose = { /* dismiss */ },
    onOpenUrl = { url -> /* open browser */ },
    onAnalyticsEvent = { event -> /* forward to your provider */ }
)
```

---

## Analytics

Analytics flow **through the SDK** on the shared canonical schema. Two
separate paths live under this heading:
`LoopsAnalyticsConfig.customerAdapter` forwards chat widget events (and your
own `dispatch` calls) to your own analytics provider — Firebase, Mixpanel, a
webhook — plus the always-on Loops sink. `LoopsAIAnalytics` /
`DataLayerCollector.ingestFirebase` are the separate collector that sends the
app's commerce funnel to Loops AI Analytics.

The web
runtime's events cross the bridge, are relabelled with
`channel: "android"` + native context (`app_version`/`device`/`os_version`),
and fan out to an always-on Loops sink plus an optional customer adapter:

```kotlin
val config = LoopsAIChatConfig(
    agentId = "your_agent_id",
    analytics = LoopsAnalyticsConfig(
        loopsSinkEndpoint = "https://<your-ingest>",         // always-on Loops sink
        customerAdapter = BlockAnalyticsAdapter("firebase") { event ->
            // Wire any on-device provider — no core dependency on it:
            firebaseAnalytics.logEvent(event.event, event.payload.toBundle())
        }
    )
)
```

Built-in adapters: `LoopsSinkAdapter`, `HttpWebhookAdapter` (raw JSON POST),
`BlockAnalyticsAdapter` (Firebase/Mixpanel/Segment without a core dependency).

### Native analytics collector

Beyond relaying widget events, the SDK ships a **native collector** that
captures app-side analytics itself. It starts **zero-touch**: creating any
`LoopsAIChatConfig` (even for an availability probe, before any chat UI is
shown) configures the pipeline, and a cold app start restores it from the
previous session before `Application.onCreate` finishes. There is no endpoint
or ingest configuration — the ingest host is derived from the chat
environment.

**Automatic events** — no code required: `screen_view` / `screen_exit` (with
duration and scroll depth), tap/touch interactions, session management
(30 min idle timeout), anonymous visitor identity, and `conversation_id`
stitching once a chat conversation goes live.

**Manual commerce events** for your funnel:

```kotlin
LoopsAIAnalytics.track("add_to_cart", mapOf(
    "value" to 890.0, "currency" to "TRY",
    "items" to listOf(mapOf("product_id" to "SKU-1", "price" to 890.0, "quantity" to 1)),
))
LoopsAIAnalytics.trackPurchase(orderId, total, "TRY", items)   // items: List<AnalyticsLineItem>
```

Also available: `trackListingItemClick`, `trackSearchSubmit`,
`trackSearchResultsUpdate`, `trackLinkClick`, `screen` (manual screen
attribution), `captureDeepLink` (campaign attribution). Events tracked before
the pipeline starts are buffered in memory (up to 50) and replayed in order.
Consented events that cannot be delivered are kept on the device and sent later.

**GA4/Firebase ingestion** — if your app already logs standard GA4 e-commerce
events (`view_item`, `view_item_list`, `select_item`, `add_to_cart`,
`remove_from_cart`, `add_to_wishlist`, `begin_checkout`, `purchase`, `search`,
`view_search_results`) through Firebase Analytics, you can forward them into
the Loops pipeline instead of re-instrumenting: Android has no method
interception, so pass each `logEvent` payload to
`DataLayerCollector.ingestFirebase(name, params)` next to your existing call —
or simply use `LoopsAIAnalytics.track`, which is the recommended path for new
instrumentation. The web `dataLayer` contract is ingested the same way.
Duplicate copies of one action arriving on different channels are
deduplicated. Opt out via `LoopsAIAnalyticsOptions(autoHookFirebase = false)`.

**Consent** — the collector is quiet until consent: events are buffered
on-device only and nothing transmits before a grant. Wire your CMP once:

```kotlin
LoopsAIChat.setAnalyticsConsent(granted)   // or fragment.setAnalyticsConsent(...)
```

Denying consent cancels in-flight sends, detaches every observer, and wipes
persisted identity/cart state. The server can additionally dictate
`consent_mode` (`auto_grant` / `explicit_opt_in`) remotely.

**Controls** — merchant-side, no app update needed: an on/off switch per
channel, a collector ruleset that maps merchant-specific event names onto
the canonical funnel (e.g. `custom_add` → `add_to_cart`), and `capture_query`
(off by default — query strings are stripped). Host-side opt-out:
`LoopsAIAnalyticsOptions(enabled = false)` on the chat config disables the
collector entirely. `autoTrackScreens` / `autoTrackTouches` can be turned off
for fully manual instrumentation.

**Privacy** — paths and properties are sanitized (numeric ids, emails and
token-shaped segments are redacted); query strings are dropped unless
explicitly enabled; no authentication credentials are ever collected.

---

## Requirements

- Android 5.0+ (API 21)
- AndroidX

---

## Security

- The WebView only loads content from Loops AI-owned domains
- Bridge uses `WebViewCompat.addWebMessageListener` with origin allowlisting (primary), falling back to `addJavascriptInterface` only when needed
- External URLs are opened in the default browser, never inside the SDK WebView
- The SDK natively owns the anonymous session: the pseudonymous
  anon id + last conversation id are persisted in app-private `SharedPreferences`
  and re-injected (`_lsuid` / `_lscid`) on every load, so the session survives
  WebView storage clears and app relaunch. No auth credentials/tokens are stored
- WebView debugging is enabled only in debug builds
- Media-capture permission requests are granted only to allowlisted origins

---

## License

Proprietary — see the [LICENSE](LICENSE) file for details.
