package com.loopsai.chat

import android.Manifest
import android.webkit.PermissionRequest
import com.loopsai.chat.internal.LoopsFileChooserCallbackHolder
import com.loopsai.chat.internal.LoopsWebMediaHelper
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LoopsWebMediaHelperTest {

    @Test
    fun `filter keeps video and audio resources`() {
        val result = LoopsWebMediaHelper.filterSupportedMediaResources(
            arrayOf(PermissionRequest.RESOURCE_VIDEO_CAPTURE, PermissionRequest.RESOURCE_AUDIO_CAPTURE)
        )
        assertEquals(listOf(PermissionRequest.RESOURCE_VIDEO_CAPTURE, PermissionRequest.RESOURCE_AUDIO_CAPTURE), result)
    }

    @Test
    fun `filter keeps video only`() {
        val result = LoopsWebMediaHelper.filterSupportedMediaResources(arrayOf(PermissionRequest.RESOURCE_VIDEO_CAPTURE))
        assertEquals(listOf(PermissionRequest.RESOURCE_VIDEO_CAPTURE), result)
    }

    @Test
    fun `filter keeps audio only`() {
        val result = LoopsWebMediaHelper.filterSupportedMediaResources(arrayOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE))
        assertEquals(listOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE), result)
    }

    @Test
    fun `filter drops unknown resources`() {
        val result = LoopsWebMediaHelper.filterSupportedMediaResources(arrayOf("unknown-resource", PermissionRequest.RESOURCE_MIDI_SYSEX))
        assertTrue(result.isEmpty())
    }

    @Test
    fun `filter deduplicates resources`() {
        val result = LoopsWebMediaHelper.filterSupportedMediaResources(
            arrayOf(PermissionRequest.RESOURCE_VIDEO_CAPTURE, PermissionRequest.RESOURCE_VIDEO_CAPTURE)
        )
        assertEquals(listOf(PermissionRequest.RESOURCE_VIDEO_CAPTURE), result)
    }

    @Test
    fun `video requires camera permission`() {
        assertEquals(listOf(Manifest.permission.CAMERA), LoopsWebMediaHelper.requiredAndroidPermissions(listOf(PermissionRequest.RESOURCE_VIDEO_CAPTURE)))
    }

    @Test
    fun `audio requires record audio permission`() {
        assertEquals(listOf(Manifest.permission.RECORD_AUDIO), LoopsWebMediaHelper.requiredAndroidPermissions(listOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE)))
    }

    @Test
    fun `video and audio require both permissions`() {
        val result = LoopsWebMediaHelper.requiredAndroidPermissions(
            listOf(PermissionRequest.RESOURCE_VIDEO_CAPTURE, PermissionRequest.RESOURCE_AUDIO_CAPTURE)
        )
        assertEquals(listOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO), result)
    }

    @Test
    fun `grantable only includes granted permissions`() {
        val result = LoopsWebMediaHelper.grantableResources(
            listOf(PermissionRequest.RESOURCE_VIDEO_CAPTURE, PermissionRequest.RESOURCE_AUDIO_CAPTURE),
            mapOf(Manifest.permission.CAMERA to true, Manifest.permission.RECORD_AUDIO to false)
        )
        assertArrayEquals(arrayOf(PermissionRequest.RESOURCE_VIDEO_CAPTURE), result)
    }

    @Test
    fun `grantable empty when all denied`() {
        val result = LoopsWebMediaHelper.grantableResources(
            listOf(PermissionRequest.RESOURCE_VIDEO_CAPTURE, PermissionRequest.RESOURCE_AUDIO_CAPTURE),
            mapOf(Manifest.permission.CAMERA to false, Manifest.permission.RECORD_AUDIO to false)
        )
        assertTrue(result.isEmpty())
    }

    @Test
    fun `grantable both when all granted`() {
        val result = LoopsWebMediaHelper.grantableResources(
            listOf(PermissionRequest.RESOURCE_VIDEO_CAPTURE, PermissionRequest.RESOURCE_AUDIO_CAPTURE),
            mapOf(Manifest.permission.CAMERA to true, Manifest.permission.RECORD_AUDIO to true)
        )
        assertArrayEquals(arrayOf(PermissionRequest.RESOURCE_VIDEO_CAPTURE, PermissionRequest.RESOURCE_AUDIO_CAPTURE), result)
    }

    @Test
    fun `mime config comma separated images collapse to image wildcard`() {
        val (primary, extra) = LoopsWebMediaHelper.resolveMimeConfig(arrayOf("image/jpeg,image/png,image/webp"))
        assertEquals("image/*", primary)
        assertArrayEquals(arrayOf("image/jpeg", "image/png", "image/webp"), extra)
    }

    @Test
    fun `mime config single image uses wildcard plus extra`() {
        val (primary, extra) = LoopsWebMediaHelper.resolveMimeConfig(arrayOf("image/png"))
        assertEquals("image/*", primary)
        assertArrayEquals(arrayOf("image/png"), extra)
    }

    @Test
    fun `mime config single non image mime passes through`() {
        val (primary, extra) = LoopsWebMediaHelper.resolveMimeConfig(arrayOf("application/pdf"))
        assertEquals("application/pdf", primary)
        assertNull(extra)
    }

    @Test
    fun `mime config empty falls back to wildcard`() {
        val (primary, extra) = LoopsWebMediaHelper.resolveMimeConfig(arrayOf())
        assertEquals("*/*", primary)
        assertNull(extra)
    }

    @Test
    fun `mime config null falls back to wildcard`() {
        val (primary, extra) = LoopsWebMediaHelper.resolveMimeConfig(null)
        assertEquals("*/*", primary)
        assertNull(extra)
    }
}

class LoopsPickerUriSafetyTest {

    @Test
    fun `external gallery content uri is allowed`() {
        assertTrue(
            LoopsWebMediaHelper.isSafePickerUri(
                scheme = "content",
                authority = "media",
                hostPackageName = "com.host.app",
                providerPackageName = "com.android.providers.media"
            )
        )
    }

    @Test
    fun `android photo picker uri is allowed`() {
        assertTrue(
            LoopsWebMediaHelper.isSafePickerUri(
                scheme = "content",
                authority = "com.android.providers.media.photopicker",
                hostPackageName = "com.host.app",
                providerPackageName = "com.android.providers.media"
            )
        )
    }

    @Test
    fun `file scheme is rejected`() {
        assertEquals(
            false,
            LoopsWebMediaHelper.isSafePickerUri(
                scheme = "file",
                authority = "",
                hostPackageName = "com.host.app",
                providerPackageName = null
            )
        )
    }

    @Test
    fun `null scheme is rejected`() {
        assertEquals(
            false,
            LoopsWebMediaHelper.isSafePickerUri(
                scheme = null,
                authority = "media",
                hostPackageName = "com.host.app",
                providerPackageName = null
            )
        )
    }

    @Test
    fun `host fileprovider authority is rejected`() {
        assertEquals(
            false,
            LoopsWebMediaHelper.isSafePickerUri(
                scheme = "content",
                authority = "com.host.app.fileprovider",
                hostPackageName = "com.host.app",
                providerPackageName = "com.host.app"
            )
        )
    }

    @Test
    fun `authority exactly matching host package is rejected`() {
        assertEquals(
            false,
            LoopsWebMediaHelper.isSafePickerUri(
                scheme = "content",
                authority = "com.host.app",
                hostPackageName = "com.host.app",
                providerPackageName = null
            )
        )
    }

    @Test
    fun `host fileprovider authority prefix rejected even without provider resolution`() {
        assertEquals(
            false,
            LoopsWebMediaHelper.isSafePickerUri(
                scheme = "content",
                authority = "com.host.app.fileprovider",
                hostPackageName = "com.host.app",
                providerPackageName = null
            )
        )
    }

    @Test
    fun `custom authority resolving to host package is rejected`() {
        assertEquals(
            false,
            LoopsWebMediaHelper.isSafePickerUri(
                scheme = "content",
                authority = "custom.auth",
                hostPackageName = "com.host.app",
                providerPackageName = "com.host.app"
            )
        )
    }

    @Test
    fun `blank authority is rejected`() {
        assertEquals(
            false,
            LoopsWebMediaHelper.isSafePickerUri(
                scheme = "content",
                authority = "  ",
                hostPackageName = "com.host.app",
                providerPackageName = null
            )
        )
    }

    @Test
    fun `android resource scheme is rejected`() {
        assertEquals(
            false,
            LoopsWebMediaHelper.isSafePickerUri(
                scheme = "android.resource",
                authority = "media",
                hostPackageName = "com.host.app",
                providerPackageName = null
            )
        )
    }

    @Test
    fun `user-prefixed host authority is rejected`() {
        assertEquals(
            false,
            LoopsWebMediaHelper.isSafePickerUri(
                scheme = "content",
                authority = "0@com.host.app.fileprovider",
                hostPackageName = "com.host.app",
                providerPackageName = null
            )
        )
    }

    @Test
    fun `different-package provider sharing host authority prefix is allowed`() {
        assertTrue(
            LoopsWebMediaHelper.isSafePickerUri(
                scheme = "content",
                authority = "com.shop.catalog.documents",
                hostPackageName = "com.shop",
                providerPackageName = "com.shop.catalog"
            )
        )
    }

    @Test
    fun `different-package provider matching host authority is allowed`() {
        assertTrue(
            LoopsWebMediaHelper.isSafePickerUri(
                scheme = "content",
                authority = "com.shop",
                hostPackageName = "com.shop",
                providerPackageName = "com.shop.companion"
            )
        )
    }

    @Test
    fun `blank resolved provider falls back to blocking host-prefixed authority`() {
        assertEquals(
            false,
            LoopsWebMediaHelper.isSafePickerUri(
                scheme = "content",
                authority = "com.shop.catalog.documents",
                hostPackageName = "com.shop",
                providerPackageName = "   "
            )
        )
    }

    @Test
    fun `cross-user host-prefixed authority falls back to blocking even if caller resolved current user`() {
        assertEquals(
            false,
            LoopsWebMediaHelper.isSafePickerUri(
                scheme = "content",
                authority = "10@com.shop.fileprovider",
                hostPackageName = "com.shop",
                providerPackageName = "com.shop.companion"
            )
        )
    }

    @Test
    fun `cross-user external authority is allowed`() {
        assertTrue(
            LoopsWebMediaHelper.isSafePickerUri(
                scheme = "content",
                authority = "10@com.android.providers.media.documents",
                hostPackageName = "com.shop",
                providerPackageName = null
            )
        )
    }

    @Test
    fun `empty uri list filters to null`() {
        assertNull(
            LoopsWebMediaHelper.filterSafePickerUris(
                uris = emptyList(),
                hostPackageName = "com.host.app",
                resolveProviderPackage = { null }
            )
        )
    }
}

class LoopsFileChooserCallbackHolderTest {

    private class RecordingCallback {
        val deliveries = mutableListOf<Array<android.net.Uri>?>()
        val callback = android.webkit.ValueCallback<Array<android.net.Uri>> { value ->
            deliveries.add(value)
        }
    }

    @Test
    fun `delivery clears the pending callback once`() {
        val holder = LoopsFileChooserCallbackHolder()
        val recording = RecordingCallback()
        holder.set(recording.callback)
        assertTrue(holder.isPending)
        holder.deliver(emptyArray())
        assertEquals(false, holder.isPending)
        assertEquals(1, recording.deliveries.size)
        holder.deliver(emptyArray())
        assertEquals(1, recording.deliveries.size)
    }

    @Test
    fun `replacing the pending callback cancels the previous one`() {
        val holder = LoopsFileChooserCallbackHolder()
        val first = RecordingCallback()
        val second = RecordingCallback()
        holder.set(first.callback)
        holder.set(second.callback)
        assertEquals(1, first.deliveries.size)
        assertNull(first.deliveries[0])
        assertEquals(0, second.deliveries.size)
        assertTrue(holder.isPending)
    }

    @Test
    fun `cancel delivers null to the pending callback`() {
        val holder = LoopsFileChooserCallbackHolder()
        val recording = RecordingCallback()
        holder.set(recording.callback)
        holder.cancel()
        assertEquals(1, recording.deliveries.size)
        assertNull(recording.deliveries[0])
        assertEquals(false, holder.isPending)
    }

    @Test
    fun `cancel without pending callback is a no-op`() {
        val holder = LoopsFileChooserCallbackHolder()
        holder.cancel()
        assertEquals(false, holder.isPending)
    }
}
